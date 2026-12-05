package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Client intent/outcome copies and navigation projections only; this is never a Session command authority. */
final class ProductSessionCatalog {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    // Finite lifetime retention: new work cannot consume the separate control allowance.
    // Original keys, including unconfirmed commands, keep their exact material in both pools.
    private static final int MAX_COMMANDS = 4096;
    private static final int MAX_WORK_COMMANDS = 3072;
    private static final int MAX_CONTROL_COMMANDS = MAX_COMMANDS - MAX_WORK_COMMANDS;
    private final ProductSessionAssembly assembly;
    private final ProductResourceStore store;
    ProductSessionCatalog(ProductSessionAssembly assembly) { this.assembly = assembly; store = assembly.catalog(); }
    record Intent(CommandLookupRef lookup, Optional<SessionRef> target, CommandReceipt.Kind kind,
            String fingerprint, byte[] canonical, boolean first, Optional<CommandIntentInput> originalControl) {
        Intent { canonical = canonical.clone(); }
        @Override public byte[] canonical() { return canonical.clone(); }
    }

    Intent prepare(CommandLookupRef lookup, Optional<SessionRef> target, CommandReceipt.Kind kind, CommandIntentInput input) {
        var canonical = CommandIntentCodec.encode(input);
        byte[] bytes = canonical.bytes();
        String digest = canonical.digest();
        return control(() -> {
            Path path = intentPath(lookup, target); boolean first = !Files.exists(path, LinkOption.NOFOLLOW_LINKS);
            var intent = new Intent(lookup, target, kind, digest, bytes, first, originalControl(kind, input));
            byte[] encoded = encode(intent);
            if (!first) {
                if (!Arrays.equals(ProductStoreLifecycle.read(path, MAX_BYTES), encoded))
                    throw new IllegalArgumentException("product.original-intent-mismatch");
                return intent;
            }
            if (kind == CommandReceipt.Kind.RESPOND) requireResponseCapability(target.orElseThrow());
            requireCapacity(kind);
            WorkspaceResourcePreparation.writeExact(path, encoded);
            return intent;
        });
    }

    /** Retains an explicitly reoffered browser original even when its first transport never reached this catalog. */
    Intent retainOriginal(CommandLookupRef lookup, Optional<SessionRef> target, CommandReceipt.Kind kind,
            CommandIntentInput input) {
        var retained = find(lookup, target);
        if (retained.isEmpty()) {
            target.ifPresent(this::requireProjection);
            return prepare(lookup, target, kind, input);
        }
        var original = retained.orElseThrow();
        var canonical = CommandIntentCodec.encode(input);
        if (original.kind() != kind || !original.fingerprint().equals(canonical.digest())
                || !Arrays.equals(original.canonical(), canonical.bytes()))
            throw new IllegalArgumentException("product.original-intent-mismatch");
        return new Intent(original.lookup(), original.target(), original.kind(), original.fingerprint(),
                original.canonical(), false, originalControl(kind, input));
    }

    Optional<Intent> find(CommandLookupRef lookup, Optional<SessionRef> target) {
        return control(() -> {
            Path path = intentPath(lookup, target);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            byte[] bytes = ProductStoreLifecycle.read(path, MAX_BYTES);
            var n = WorkspaceResourceDocuments.read(bytes, MAX_BYTES);
            var intent = new Intent(lookup, target, CommandReceipt.Kind.valueOf(text(n, "kind")), text(n, "fingerprint"),
                    Base64.getDecoder().decode(text(n, "canonicalIntent")), false, Optional.empty());
            if (!Arrays.equals(bytes, encode(intent)) || !("sha256:" + WorkspaceResourceDocuments.digest(intent.canonical)).equals(intent.fingerprint))
                throw new IllegalStateException("product.original-intent-invalid");
            return Optional.of(intent);
        });
    }

    void accepted(Intent intent, CommandReceipt receipt) {
        control(() -> {
            requireReceipt(intent, receipt);
            boolean managed = receipt.effectiveProfile().value().execution() instanceof io.github.ohyusu.longo.api.profile.EffectiveProfile.PgExecution;
            if ((assembly.mode() == ProductSessionAssembly.Mode.MANAGED) != managed)
                throw new IllegalStateException("product.execution-profile-mismatch");
            WorkspaceResourcePreparation.writeExact(intentPath(intent.lookup, intent.target).resolveSibling(key(intent.lookup, intent.target) + ".receipt.json"),
                    CommandReceiptCodec.encode(receipt).bytes());
            if (receipt.result() instanceof CommandReceipt.SessionCreated created) project(intent, receipt, created.sessionRef());
            else if (receipt.result() instanceof CommandReceipt.SessionForked forked) project(intent, receipt, forked.sessionRef());
            return null;
        });
    }

    record CreationProjection(CommandLookupRef lookup, String receiptDigest) {}
    enum WorkspacePreparation { PREPARING, READY, FAILED }

    void requireProjection(SessionRef ref) { requireCreationProjection(ref); }

    CreationProjection requireCreationProjection(SessionRef ref) {
        return control(() -> readCreationProjection(ref));
    }

    private CreationProjection readCreationProjection(SessionRef ref) throws IOException {
        byte[] bytes = ProductStoreLifecycle.read(projectionPath(ref), MAX_BYTES);
        var n = WorkspaceResourceDocuments.read(bytes, MAX_BYTES);
        var lookup = CommandLookupRef.of(text(n, "creationScope"), CommandKey.of(text(n, "creationKey")));
        if (!Arrays.equals(bytes, projection(ref, lookup, text(n, "creationReceiptDigest"))))
            throw new IllegalStateException("product.session-reference-mismatch");
        return new CreationProjection(lookup, text(n, "creationReceiptDigest"));
    }

    /** Called under the original store lock, only before retaining a new response intent. */
    private void requireResponseCapability(SessionRef ref) {
        final boolean unsupported;
        try {
            var creation = readCreationProjection(ref);
            var path = intentPath(creation.lookup(), Optional.empty())
                    .resolveSibling(key(creation.lookup(), Optional.empty()) + ".receipt.json");
            byte[] bytes = ProductStoreLifecycle.read(path, CommandReceiptCodec.MAX_BYTES);
            var receipt = CommandReceiptReader.read(bytes);
            var encoded = CommandReceiptCodec.encode(receipt);
            SessionRef original = receipt.result() instanceof CommandReceipt.SessionCreated created ? created.sessionRef()
                    : receipt.result() instanceof CommandReceipt.SessionForked forked ? forked.sessionRef() : null;
            if (!ref.equals(original) || !creation.lookup().scope().equals(receipt.commandRef().scope())
                    || !encoded.digest().equals(creation.receiptDigest()) || !Arrays.equals(bytes, encoded.bytes()))
                return;
            unsupported = !receipt.effectiveProfile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND);
        } catch (IOException | RuntimeException unavailable) {
            // An unverifiable local copy cannot establish a denial; the original authority still decides.
            return;
        }
        if (unsupported) throw new UnsupportedOperationException("product.response-not-supported");
    }

    /** Derived from retained original files; no second capacity ledger or retirement authority. */
    private void requireCapacity(CommandReceipt.Kind kind) throws IOException {
        boolean controls = isControl(kind);
        int total = 0, matching = 0;
        try (var entries = Files.newDirectoryStream(directory("client-outbox"), "*.intent.json")) {
            for (Path entry : entries) {
                if (++total > MAX_COMMANDS) throw new IllegalStateException("product.client-outbox-capacity");
                var fields = WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(entry, MAX_BYTES), MAX_BYTES);
                if (isControl(CommandReceipt.Kind.valueOf(text(fields, "kind"))) == controls) matching++;
            }
        }
        int limit = controls ? MAX_CONTROL_COMMANDS : MAX_WORK_COMMANDS;
        if (total >= MAX_COMMANDS || matching >= limit)
            throw new IllegalStateException(controls ? "product.client-control-outbox-capacity" : "product.client-work-outbox-capacity");
    }

    private static boolean isControl(CommandReceipt.Kind kind) {
        return kind == CommandReceipt.Kind.CANCEL_TURN || kind == CommandReceipt.Kind.RESPOND
                || kind == CommandReceipt.Kind.PAUSE_TURN || kind == CommandReceipt.Kind.RESUME_TURN;
    }

    void requireReady(SessionRef ref) {
        if (workspacePreparation(ref).orElse(null) != WorkspacePreparation.READY)
            throw new IllegalStateException("session.workspace-not-ready");
    }

    /** Local state only; callers must authenticate the original creation and resource binding separately. */
    Optional<WorkspacePreparation> workspacePreparation(SessionRef ref) {
        requireProjection(ref);
        return control(() -> {
            Path original = store.resourceDataDirectory().resolve("catalog-v10/sessions").resolve(ProductSessionIdentity.storageKey(ref));
            if (!Files.exists(original.resolve("metadata.json"), LinkOption.NOFOLLOW_LINKS))
                return Optional.empty();
            byte[] planBytes = ProductStoreLifecycle.read(original.resolve("resource-plan.json"), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            var plan = WorkspaceResourceDocuments.readPlan(planBytes);
            plan.requireLayout(store.resourceDataDirectory());
            if (!plan.storeId().equals(store.storeId())) throw new IllegalStateException("product.resource-store-mismatch");
            if (!plan.ownerSessionId().equals(ProductSessionIdentity.alias(ref))) throw new IllegalStateException("product.session-reference-mismatch");
            byte[] metadata = ProductStoreLifecycle.read(original.resolve("metadata.json"), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            WorkspaceResourcePreparation.requireMetadataBinding(metadata, plan, WorkspaceResourceDocuments.digest(planBytes));
            var relation = WorkspaceResourceDocuments.object(WorkspaceResourceDocuments.read(metadata, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES), "resourceRelation");
            return Optional.of(WorkspacePreparation.valueOf(text(relation, "workspacePreparation")));
        });
    }

    void requireReceipt(Intent intent, CommandReceipt receipt) {
        if (receipt.kind() != intent.kind || !receipt.commandRef().scope().equals(intent.lookup.scope())
                || !receipt.intentFingerprint().version().equals(CommandIntentCodec.INTENT_VERSION)
                || !receipt.intentFingerprint().digest().equals(intent.fingerprint))
            throw new IllegalStateException("product.original-receipt-mismatch");
        var expected = intent.originalControl().flatMap(input -> expectedControlResult(input, receipt.commandRef()));
        if (expected.isPresent() && !expected.orElseThrow().equals(receipt.result()))
            throw new IllegalStateException("product.original-receipt-target-mismatch");
        if (intent.target.isPresent() && receipt.result() instanceof CommandReceipt.TurnAccepted turn
                && !turn.turnRef().sessionRef().equals(intent.target.orElseThrow())) throw new IllegalStateException("product.session-reference-mismatch");
    }

    // Derived from the canonical input supplied to prepare/retainOriginal; never another persisted fact.
    private static Optional<CommandIntentInput> originalControl(CommandReceipt.Kind kind, CommandIntentInput input) {
        return isControl(kind) ? Optional.of(input) : Optional.empty();
    }
    private static Optional<CommandReceipt.Result> expectedControlResult(CommandIntentInput input, CommandRef command) {
        if (input instanceof CommandIntentInput.CancelTurn cancel)
            return Optional.of(CommandReceipt.TurnTargeted.of(cancel.target()));
        if (input instanceof CommandIntentInput.Respond respond)
            return Optional.of(CommandReceipt.InteractionTargeted.of(respond.target()));
        if (input instanceof CommandIntentInput.PauseTurn pause)
            return Optional.of(CommandReceipt.PauseCauseTargeted.of(pause.target(), PauseCauseRef.of(pause.target(), command)));
        if (input instanceof CommandIntentInput.ResumeTurn resume)
            return Optional.of(CommandReceipt.PauseCauseTargeted.of(resume.target(), resume.request().causeRef()));
        return Optional.empty();
    }

    private void project(Intent intent, CommandReceipt receipt, SessionRef ref) throws IOException {
        WorkspaceResourcePreparation.writeExact(projectionPath(ref), projection(ref, intent.lookup, CommandReceiptCodec.encode(receipt).digest()));
    }
    private byte[] projection(SessionRef ref, CommandLookupRef lookup, String receiptDigest) {
        return WorkspaceResourceDocuments.encode(Map.of("schema", "cfa.product-session-projection/1", "storeId", store.storeId().toString(),
                "scope", ref.scope(), "sessionId", ref.sessionId(), "internalAlias", ProductSessionIdentity.alias(ref).value(),
                "storageKey", ProductSessionIdentity.storageKey(ref), "creationScope", lookup.scope(), "creationKey", lookup.key().value(),
                "creationReceiptDigest", receiptDigest, "mode", assembly.mode().name()), MAX_BYTES);
    }
    private byte[] encode(Intent intent) {
        var fields = new LinkedHashMap<String,Object>(); fields.put("schema", "cfa.product-client-intent/1"); fields.put("storeId", store.storeId().toString());
        fields.put("mode", assembly.mode().name()); fields.put("scope", intent.lookup.scope()); fields.put("key", intent.lookup.key().value());
        intent.target.ifPresent(ref -> fields.put("target", Map.of("scope", ref.scope(), "sessionId", ref.sessionId())));
        fields.put("kind", intent.kind.name()); fields.put("fingerprint", intent.fingerprint);
        fields.put("canonicalIntent", Base64.getEncoder().encodeToString(intent.canonical));
        return WorkspaceResourceDocuments.encode(fields, MAX_BYTES);
    }
    private String key(CommandLookupRef lookup, Optional<SessionRef> target) {
        return target.map(ref -> ProductSessionIdentity.framed("cfa.product-session-command/1", ref.scope(), ref.sessionId(), lookup.key().value()))
                .orElseGet(() -> ProductSessionIdentity.framed("cfa.product-parent-command/1", lookup.scope(), lookup.key().value()));
    }
    private Path intentPath(CommandLookupRef lookup, Optional<SessionRef> target) throws IOException {
        return directory("client-outbox").resolve(key(lookup, target) + ".intent.json");
    }
    private Path projectionPath(SessionRef ref) throws IOException { return directory("session-projections").resolve(ProductSessionIdentity.storageKey(ref) + ".json"); }
    private Path directory(String name) throws IOException {
        return OwnerPrivateStateFiles.privateDirectory(store.resourceDataDirectory().resolve("catalog-v10").resolve(name), "Product client projection");
    }
    private <T> T control(OwnerPrivateStateFiles.LockedOperation<T> action) { return store.withProductControl(action); }
    private static String text(tools.jackson.databind.JsonNode value, String key) { return WorkspaceResourceDocuments.string(value, key); }
}
