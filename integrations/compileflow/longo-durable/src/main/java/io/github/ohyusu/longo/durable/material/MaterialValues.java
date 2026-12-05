package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.time.Instant;
import java.security.*;
import java.util.*;
import java.util.function.*;

/**
 * Package-private exact structural codec support; there is no reflective or untyped material arm.
 */
final class MaterialValues {
    static final int MAX_BYTES = 256 * 1024;

    private MaterialValues() {
    }

    static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Invalid material: " + field);
    }

    static void same(Object a, Object b, String label) {
        if (!Objects.equals(a, b)) {
            throw invalid(label);
        }
    }

    static Instant instant(Instant value) {
        WireScalars.microInstant(value);
        return value;
    }

    static String text(String value, int min, int max, String label) {
        WireScalars.unicode(value, label, max);
        if (value.codePointCount(0, value.length()) < min) {
            throw invalid(label);
        }
        return value;
    }

    static <T> List<T> list(List<T> values, int min, int max, boolean set, UnaryOperator<T> check) {
        Objects.requireNonNull(values, "values");
        int size = values.size();
        if (size < min || size > max) {
            throw invalid("collection size");
        }
        List<T> result = new ArrayList<>(size);
        for (T value : values) {
            result.add(check.apply(Objects.requireNonNull(value, "item")));
            if (result.size() > max) {
                throw invalid("collection size");
            }
        }
        if (result.size() < min) {
            throw invalid("collection size");
        }
        if (set) {
            result.sort(Comparator.comparing(MaterialValues::sortKey));
            for (int i = 1; i < result.size(); i++) {
                if (sortKey(result.get(i - 1)).equals(sortKey(result.get(i)))) {
                    throw invalid("duplicate set item");
                }
            }
        }
        return List.copyOf(result);
    }

    private static String sortKey(Object value) {
        return value instanceof Enum<?> e ? e.name() : (String) value;
    }

    static <T> Map<String, T> map(Map<String, T> values, int min, int max) {
        Objects.requireNonNull(values, "values");
        if (values.size() < min || values.size() > max) {
            throw invalid("map size");
        }
        Map<String, T> result = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            String key = WireScalars.opaqueRef(k, "map key");
            if (result.putIfAbsent(key, Objects.requireNonNull(v, "map value")) != null) {
                throw invalid("duplicate map key");
            }
            if (result.size() > max) {
                throw invalid("map size");
            }
        });
        if (result.size() < min) {
            throw invalid("map size");
        }
        return Collections.unmodifiableMap(result);
    }

    static <T> T read(byte[] bytes, String expected, Function<RawJsonValue, T> parser) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > MAX_BYTES) {
            throw invalid("material size");
        }
        byte[] original = bytes.clone();
        T result = parser.apply(StrictJsonReader.read(original, MAX_BYTES).root());
        CanonicalMaterial encoded = encode(fieldsOf(result));
        if (!Arrays.equals(original, encoded.bytes())) {
            throw invalid("noncanonical bytes");
        }
        if (expected != null) {
            same(WireScalars.digest(expected, "expectedDigest"), encoded.digest(), "digest");
        }
        return result;
    }

    static CanonicalMaterial encode(Map<String, Object> fields) {
        return InternalMaterialCodec.encode(fields, MAX_BYTES);
    }

    static Map<String, Object> fields(Object... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("Field pairs");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Optional<?> optional) {
                if (optional.isEmpty()) {
                    continue;
                }
                value = optional.orElseThrow();
            }
            if (result.putIfAbsent((String) pairs[i], node(value)) != null) {
                throw invalid("duplicate field");
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static Object node(Object value) {
        Objects.requireNonNull(value, "field");
        if (value instanceof String || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Long number) {
            return Long.toString(number);
        }
        if (value instanceof Instant instant) {
            return WireScalars.microInstant(instant);
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        if (value instanceof List<?> list) {
            return list.stream().map(MaterialValues::node).toList();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put((String) k, node(v)));
            return Collections.unmodifiableMap(result);
        }
        return fieldsOf(value);
    }

    private static Map<String, Object> fieldsOf(Object value) {
        if (value instanceof BusinessReceipt v) return v.fields();
        if (value instanceof PreparedBusinessOperation v) return v.fields();
        if (value instanceof BusinessToolBinding v) return v.fields();
        if (value instanceof BusinessResourceContract v) return v.fields();
        if (value instanceof PreparedWorkspaceMutation v) return v.fields();
        if (value instanceof PreparedWorkspaceCommand v) return v.fields();
        if (value instanceof SessionRef v) {
            return fields("scope", v.scope(), "sessionId", v.sessionId());
        }
        if (value instanceof TurnRef v) {
            return fields("sessionRef", v.sessionRef(), "turnId", v.turnId());
        }
        if (value instanceof CommandRef v) {
            return fields("scope", v.scope(), "commandId", v.commandId());
        }
        if (value instanceof InteractionRef v) {
            return fields("turnRef", v.turnRef(), "interactionId", v.interactionId());
        }
        if (value instanceof ActorRef v) {
            return v.fields();
        }
        if (value instanceof ScopeContext v) {
            return v.fields();
        }
        if (value instanceof RunRef v) {
            return v.fields();
        }
        if (value instanceof OccurrenceRef v) {
            return v.fields();
        }
        if (value instanceof StepRef v) {
            return v.fields();
        }
        if (value instanceof Blob v) {
            return v.fields();
        }
        if (value instanceof SchemaContent v) {
            return v.fields();
        }
        if (value instanceof ImplementationDescriptor v) {
            return v.fields();
        }
        if (value instanceof ArtifactReference v) {
            return v.fields();
        }
        if (value instanceof PlatformRequirements v) {
            return v.fields();
        }
        if (value instanceof ExecutionArtifacts v) {
            return v.fields();
        }
        if (value instanceof ModelBinding v) {
            return v.fields();
        }
        if (value instanceof PgWriteToolBinding v) {
            return v.fields();
        }
        if (value instanceof ReadToolBinding v) {
            return v.fields();
        }
        if (value instanceof WorkspaceToolBinding v) {
            return v.fields();
        }
        if (value instanceof PolicyBinding v) {
            return v.fields();
        }
        if (value instanceof SkillMaterials v) {
            return v.fields();
        }
        if (value instanceof Policies v) {
            return v.fields();
        }
        if (value instanceof CodecDescriptor v) {
            return v.fields();
        }
        if (value instanceof RuntimeContract v) {
            return v.fields();
        }
        if (value instanceof PgResourceContract v) {
            return v.fields();
        }
        if (value instanceof ReadResourceContract v) {
            return v.fields();
        }
        if (value instanceof WorkspaceResourceContract v) {
            return v.fields();
        }
        if (value instanceof CredentialSlot v) {
            return v.fields();
        }
        if (value instanceof ReleaseManifest v) {
            return v.fields();
        }
        if (value instanceof SecurityAuthority v) {
            return v.fields();
        }
        if (value instanceof CommandTrust v) {
            return v.fields();
        }
        if (value instanceof TargetResource v) {
            return v.fields();
        }
        if (value instanceof BusinessKey v) {
            return v.fields();
        }
        if (value instanceof BusinessOperationIdentity v) {
            return v.fields();
        }
        if (value instanceof RefundParameters v) {
            return v.fields();
        }
        if (value instanceof RefundIntent v) {
            return v.fields();
        }
        if (value instanceof ResourceBinding v) {
            return v.fields();
        }
        if (value instanceof ResolvedModelBinding v) {
            return v.fields();
        }
        if (value instanceof SessionBinding v) {
            return v.fields();
        }
        if (value instanceof CommandMaterial v) {
            return v.fields();
        }
        if (value instanceof StepMaterial v) {
            return v.fields();
        }
        if (value instanceof PreparedCall v) {
            return v.fields();
        }
        if (value instanceof ApprovalFact v) {
            return v.fields();
        }
        if (value instanceof TargetAuthEvidence v) {
            return v.fields();
        }
        if (value instanceof CredentialResolutionEvidence v) {
            return v.fields();
        }
        if (value instanceof BudgetEvidence v) {
            return v.fields();
        }
        if (value instanceof ExecutionAuthorityEvidence v) {
            return v.fields();
        }
        if (value instanceof InvocationAuthority v) {
            return v.fields();
        }
        if (value instanceof RuntimeDescriptor v) {
            return v.fields();
        }
        if (value instanceof RuntimeCompatibility v) {
            return v.fields();
        }
        if (value instanceof RuntimeAttestation v) {
            return v.fields();
        }
        if (value instanceof DispatchEvidence v) {
            return v.fields();
        }
        if (value instanceof RefundResult v) {
            return v.fields();
        }
        if (value instanceof TargetReceipt v) {
            return v.fields();
        }
        if (value instanceof StorageHeader v) {
            return v.fields();
        }
        if (value instanceof CredentialRef v) {
            return v.fields();
        }
        if (value instanceof ReadRecovery v) {
            return v.fields();
        }
        if (value instanceof ApprovalDecision.Approve v) {
            return v.fields();
        }
        if (value instanceof ApprovalDecision.Reject v) {
            return v.fields();
        }
        if (value instanceof NativeAdoptionEvidence v) {
            return v.fields();
        }
        if (value instanceof AuthorityCut v) {
            return v.fields();
        }
        if (value instanceof ApprovalPolicyMaterial v) {
            return v.fields();
        }
        throw invalid("unsupported typed value");
    }

    static ToolBinding toolBinding(RawJsonValue input) {
        return switch (discriminator(input, "kind")) {
            case "BUSINESS_QUERYABLE_WRITE" -> BusinessToolBinding.from(input);
            case "PG_REFUND_EXACT" -> PgWriteToolBinding.from(input);
            case "READ_TOOL" -> ReadToolBinding.from(input);
            case "WORKSPACE_MUTATION", "WORKSPACE_COMMAND" -> WorkspaceToolBinding.from(input);
            default -> throw invalid("ToolBinding kind");
        };
    }

    static ResourceContract resourceContract(RawJsonValue input) {
        return switch (discriminator(input, "kind")) {
            case "BUSINESS_RECEIPT_TARGET_V1" -> BusinessResourceContract.from(input);
            case "PG_REFUND_TARGET_V1" -> PgResourceContract.from(input);
            case "READ_RESOURCE" -> ReadResourceContract.from(input);
            case "WORKSPACE_RESOURCE_V1" -> WorkspaceResourceContract.from(input);
            default -> throw invalid("ResourceContract kind");
        };
    }

    static ApprovalDecision approvalDecision(RawJsonValue input) {
        return switch (discriminator(input, "kind")) {
            case "APPROVE" -> ApprovalDecision.Approve.from(input);
            case "REJECT" -> ApprovalDecision.Reject.from(input);
            default -> throw invalid("ApprovalDecision kind");
        };
    }

    static String string(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue s) {
            return s.value();
        }
        throw invalid("expected text");
    }

    static <E extends Enum<E>> E enumeration(RawJsonValue value, Class<E> type) {
        try {
            return Enum.valueOf(type, string(value));
        } catch (RuntimeException e) {
            throw invalid("enum value");
        }
    }

    static String discriminator(RawJsonValue input, String name) {
        if (!(input instanceof RawJsonValue.ObjectValue object)) {
            throw invalid("object");
        }
        return string(object.member(name).orElseThrow(() -> invalid(name)));
    }

    static Fields object(RawJsonValue input, Set<String> fields) {
        return object(input, fields, fields);
    }

    static Fields object(RawJsonValue input, Set<String> allowed, Set<String> required) {
        if (!(input instanceof RawJsonValue.ObjectValue object)) {
            throw invalid("object");
        }
        if (!allowed.containsAll(object.members().keySet()) || !object.members().keySet().containsAll(required)) {
            throw invalid("field set");
        }
        if (object.members().containsValue(RawJsonValue.NullValue.INSTANCE)) {
            throw invalid("explicit null");
        }
        return new Fields(object);
    }

    static <T> List<T> array(RawJsonValue input, boolean orderedSet, Function<RawJsonValue, T> parser) {
        if (!(input instanceof RawJsonValue.ArrayValue array)) {
            throw invalid("array");
        }
        List<T> result = array.elements().stream().map(parser).toList();
        if (orderedSet) {
            for (int i = 1; i < result.size(); i++) {
                if (sortKey(result.get(i - 1)).compareTo(sortKey(result.get(i))) >= 0) {
                    throw invalid("noncanonical set order");
                }
            }
        }
        return result;
    }

    static <T> Map<String, T> dictionary(RawJsonValue input, Function<RawJsonValue, T> parser) {
        if (!(input instanceof RawJsonValue.ObjectValue object)) {
            throw invalid("dictionary");
        }
        Map<String, T> result = new LinkedHashMap<>();
        object
            .members()
            .forEach((k, v) -> result.put(k, parser.apply(v)));
        return result;
    }

    static SessionRef sessionRef(RawJsonValue input) {
        var f = object(input, Set.of("scope", "sessionId"));
        return SessionRef.of(string(f.get("scope")), string(f.get("sessionId")));
    }

    static TurnRef turnRef(RawJsonValue input) {
        var f = object(input, Set.of("sessionRef", "turnId"));
        return TurnRef.of(sessionRef(f.get("sessionRef")), string(f.get("turnId")));
    }

    static CommandRef commandRef(RawJsonValue input) {
        var f = object(input, Set.of("scope", "commandId"));
        return CommandRef.of(string(f.get("scope")), string(f.get("commandId")));
    }

    static InteractionRef interactionRef(RawJsonValue input) {
        var f = object(input, Set.of("turnRef", "interactionId"));
        return InteractionRef.of(turnRef(f.get("turnRef")), string(f.get("interactionId")));
    }

    static void sameDomain(BusinessKey key, TargetResource resource) {
        same(key.targetAuthorityId(), resource.targetAuthorityId(), "target authority");
        same(key.tenantId(), resource.tenantId(), "tenant");
        same(key.applicationId(), resource.applicationId(), "application");
        // The business operation namespace and resource namespace are independent contracts.
    }

    static String sha(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    record Fields(RawJsonValue.ObjectValue object) {
        RawJsonValue get(String name) {
            return object.member(name).orElseThrow(() -> invalid(name));
        }

        boolean has(String name) {
            return object.member(name).isPresent();
        }
    }
}
