package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.SessionEvent;
import io.github.ohyusu.longo.api.session.SessionSnapshot;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import java.time.Instant;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.*;

/** Derived immutable cuts over the original Session journal and command ledger; no execution authority. */
final class LocalSessionViews {
    private final AgentSession session;
    private static final int TOKEN_BODY_BYTES = 37;
    private static final int TOKEN_SIGNATURE_BYTES = 32;
    private final SecureRandom random = new SecureRandom();
    private final byte[] tokenKey = new byte[32];
    private final String view = LocalSessionAccess.id("view");
    private final LocalCollectionCursor collectionCursors;
    private final Map<Long, Cut> cuts = new LinkedHashMap<>();
    private final Map<String, Token> tokens = new HashMap<>();
    private final Map<String, Material> materials = new LinkedHashMap<>();
    LocalSessionAccess.SnapshotBudget budget = new LocalSessionAccess.SnapshotBudget();
    LocalSessionViews(AgentSession session) {
        this.session = session; random.nextBytes(tokenKey);
        collectionCursors = new LocalCollectionCursor(tokenKey, session.publicRef.scope(), view);
    }

    ReadCut readCut() { return ReadCut.of(session.publicRef.scope(), session.revision, view, session.now()); }
    CommandLookup command(String key) {
        ReadCut cut = readCut();
        AgentSession.CommandEntry entry = session.commands.get(key);
        return entry == null ? CommandLookup.absent(session.publicRef.scope(), cut, ReceiptCoverage.of(session.revision))
            : CommandLookup.found(session.publicRef.scope(), cut, ReceiptCoverage.of(session.revision), commandView(entry));
    }
    private CommandView commandView(AgentSession.CommandEntry entry) {
        Optional<ControlObservation> control = Optional.empty();
        if (entry.disposition != null) {
            ControlObservation.Application application;
            var d = entry.disposition;
            if (d.status() == ControlApplicationStatus.PENDING) application = ControlObservation.Application.pending();
            else if (d.status() == ControlApplicationStatus.UNKNOWN) application = ControlObservation.Application.unknown(d.code(), Optional.empty());
            else if (d.status() == ControlApplicationStatus.NOT_APPLIED && entry.dispatched) {
                // A negative acknowledgement describes one delivery only. It is not immutable
                // logical preclusion, even though the original local dispatcher makes no retry.
                application = ControlObservation.Application.unknown("LOCAL_CANCEL_REJECTED_WITHOUT_PRECLUSION", Optional.empty());
            } else {
                if (entry.evidenceRef == null || entry.evidenceBasis == null)
                    throw new IllegalStateException("Original control evidence unavailable");
                application = d.status() == ControlApplicationStatus.APPLIED
                    ? ControlObservation.Application.applied(entry.evidenceBasis, entry.dispositionAt, entry.evidenceRef)
                    : ControlObservation.Application.notApplied(entry.evidenceBasis, entry.dispositionAt, entry.evidenceRef);
            }
            control = Optional.of(ControlObservation.of(entry.original.commandRef(), d.updatedRevision(), entry.original.result(), application));
        }
        return CommandView.of(entry.original, control);
    }

    TurnResponse turn(TurnRef target) {
        AgentSession.TurnEntry turn = requireTurn(target);
        ReadCut observed = readCut();
        Cut staging = new Cut(observed, "", observed.observedAt().plusSeconds(collectionMaxAge()));
        long head = session.historyHead;
        Projection projection = project(turn, turn.executionId, head, staging);
        String outputs = collection(target, LocalCollectionCursor.OUTPUTS, turn.executionId, head, staging, projection.outputs);
        String effects = collection(target, LocalCollectionCursor.EFFECTS, turn.executionId, head, staging, projection.effects);
        TurnResponse response = TurnResponse.of(observed, summary(turn, staging, projection, outputs, effects));
        SessionObservationCodec.encode(response);
        publishMaterials(staging);
        return response;
    }
    private AgentSession.TurnEntry requireTurn(TurnRef ref) {
        if (!session.publicRef.equals(ref.sessionRef())) throw LocalSessionAccess.readFailure("NOT_FOUND");
        AgentSession.TurnEntry turn = session.turns.get(ref.turnId());
        if (turn == null) throw LocalSessionAccess.readFailure("NOT_FOUND");
        return turn;
    }
    SessionConfigurationResponse configuration() {
        if (session.configuration == null) throw LocalSessionAccess.readFailure("OBSERVATION_UNAVAILABLE");
        return new SessionConfigurationResponse(readCut(), session.configuration);
    }
    SessionSnapshot snapshot() { return capture().snapshot; }

    private Cut capture() {
        Instant now = session.now();
        expire(now);
        Cut prior = cuts.get(session.revision);
        if (prior != null) return prior;
        String snapshot = LocalSessionAccess.id("snapshot");
        Instant expires = now.plusSeconds(collectionMaxAge());
        Cut cut = new Cut(readCut(), snapshot, expires);
        cut.commands = session.commands.values().stream().map(this::commandView).toList();
        List<TurnView> turns = new ArrayList<>();
        for (AgentSession.TurnEntry entry : session.turns.values()) turns.add(turnView(entry, cut));
        cut.turns = List.copyOf(turns);
        String commands = pages(cut, "commands", null, cut.commands);
        String turnPages = pages(cut, "turns", null, cut.turns);
        String interactions = pages(cut, "interactions", null, List.of());
        String tail = eventToken(session.events.size(), now);
        var collections = SessionSnapshot.Collections.of(
            SessionSnapshot.Collection.of(cut.commands.size(), commands),
            SessionSnapshot.Collection.of(cut.turns.size(), turnPages),
            SessionSnapshot.Collection.of(0, interactions));
        var lifecycle = session.sealed || session.closed ? SessionSnapshot.Lifecycle.SEALED
            : session.newWorkClosed ? SessionSnapshot.Lifecycle.NEW_WORK_CLOSED
            : SessionSnapshot.Lifecycle.OPEN;
        cut.snapshot = SessionSnapshot.of(snapshot, session.publicRef,
            cut.readCut, lifecycle, session.configuration == null ? 0 : session.configuration.revision(), session.historyHead, collections, tail, expires);
        SessionObservationCodec.encode(cut.snapshot);
        budget.reserve(snapshot, now, expires);
        // Publish the cut and its roots only after the shared owner budget has admitted it.
        publishMaterials(cut);
        tokens.putAll(cut.pages);
        cuts.put(session.revision, cut);
        return cut;
    }

    private TurnView turnView(AgentSession.TurnEntry turn, Cut cut) {
        TurnRef ref = TurnRef.of(session.publicRef, turn.turnRef().turnId());
        Projection projection = project(turn, turn.executionId, session.historyHead, cut);
        String outputRef = pages(cut, "outputs", ref, projection.outputs);
        String effectRef = pages(cut, "effects", ref, projection.effects);
        return summary(turn, cut, projection, outputRef, effectRef);
    }

    // Only committed prefix facts and proposal-time bindings can affect this projection.
    private Projection project(AgentSession.TurnEntry turn, String originalRun, long head, Cut cut) {
        if (head < 0 || head > session.historyHead || head > session.committed.size()) throw sourceUnavailable();
        List<OutputRef> outputs = new ArrayList<>();
        Map<String, SessionEntry> results = new LinkedHashMap<>();
        Map<String, SessionEntry> proposals = new LinkedHashMap<>();
        int committedPrefixLength = Math.toIntExact(head);
        for (int index = 0; index < committedPrefixLength; index++) {
            SessionEntry entry = session.committed.get(index);
            if (entry.sequence() != index + 1L || session.committedAt.get(entry.sequence()) == null) throw sourceUnavailable();
            if (originalRun == null || !entry.runId().value().equals(originalRun)) continue;
            var message = entry.message();
            for (var call : message.toolCalls())
                if (proposals.putIfAbsent(call.id().value(), entry) != null) throw sourceUnavailable();
            if (message.role() == MessageRole.TOOL) {
                var payload = message.toolResultPayload().orElseThrow();
                CanonicalMaterial encoded = PublicContentCodec.toolResultPayload(payload);
                var materialRef = PublicMaterialRef.of(encoded.digest(), PublicMaterialRef.Kind.TOOL_RESULT, encoded.bytes().length);
                retain(cut, materialRef, encoded.bytes(), PublicContent.ToolResult.of(materialRef, payload));
                outputs.add(OutputRef.of("output_" + entry.sequence(), OutputRef.Kind.TOOL_RESULT, encoded.digest(), encoded.bytes().length, "application/json"));
                String callId = message.inResponseTo().orElseThrow().value();
                if (results.putIfAbsent(callId, entry) != null) throw sourceUnavailable();
            } else if (message.role() == MessageRole.ASSISTANT && !message.content().isEmpty()) {
                CanonicalMaterial encoded = PublicContentCodec.messagePayload(message.content());
                var materialRef = PublicMaterialRef.of(encoded.digest(), PublicMaterialRef.Kind.MESSAGE, encoded.bytes().length);
                retain(cut, materialRef, encoded.bytes(), PublicContent.Message.of(materialRef, message.content()));
                outputs.add(OutputRef.of("output_" + entry.sequence(), OutputRef.Kind.MESSAGE, encoded.digest(), encoded.bytes().length, "application/json"));
            }
        }
        List<EffectObservation> effects = new ArrayList<>();
        boolean partial = false;
        for (var proposal : proposals.entrySet()) {
            String call = proposal.getKey();
            AgentSession.ToolProvenance provenance = turn.toolSources.get(call);
            if (provenance != null && (provenance.proposalSequence() != proposal.getValue().sequence()
                    || !Objects.equals(provenance.executionId(), originalRun))) throw sourceUnavailable();
            var actualKind = provenance == null ? null : provenance.kind();
            if (actualKind == null) { partial = true; continue; }
            var kind = switch (actualKind) {
                case READ_ONLY -> EffectObservation.EffectKind.READ;
                case WRITE -> EffectObservation.EffectKind.WRITE;
                default -> EffectObservation.EffectKind.EXTERNAL_WORK;
            };
            var op = OperationRef.of(session.publicRef.scope(), "operation_" + proposal.getValue().sequence() + "_" +
                proposal.getValue().message().toolCalls().stream().map(c -> c.id().value()).toList().indexOf(call));
            SessionEntry result = results.get(call);
            boolean allowed = Boolean.TRUE.equals(provenance.dispatchable());
            boolean notDispatchable = Boolean.FALSE.equals(provenance.dispatchable());
            var knowledge = EffectObservation.EffectKnowledge.UNKNOWN;
            var dispatch = notDispatchable ? EffectObservation.DispatchKnowledge.NOT_DISPATCHED : EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED;
            EffectEvidence.Basis basis = EffectEvidence.Basis.NATIVE_DISPATCH;
            if (kind == EffectObservation.EffectKind.READ && notDispatchable) {
                knowledge = EffectObservation.EffectKnowledge.NOT_APPLIED; basis = EffectEvidence.Basis.PRE_DISPATCH_DECISION;
            } else if (result != null && kind == EffectObservation.EffectKind.READ
                    && result.message().toolResult().orElseThrow().outcome() == ToolResult.Outcome.SUCCEEDED) {
                knowledge = EffectObservation.EffectKnowledge.APPLIED; dispatch = EffectObservation.DispatchKnowledge.ACKNOWLEDGED;
                basis = EffectEvidence.Basis.READ_RESULT;
            }
            // Arbitrary write/external handler success is not a target receipt, so its business effect remains UNKNOWN.
            Map<String,Object> original = new LinkedHashMap<>();
            original.put("schema", "cfa.local-effect-source/1"); original.put("sessionScope", session.publicRef.scope());
            original.put("runId", originalRun); original.put("callId", call); original.put("kind", actualKind.name());
            original.put("dispatchPlanKnown", provenance.dispatchable() != null); original.put("dispatchable", allowed); original.put("proposalSequence", Long.toString(proposal.getValue().sequence()));
            if (result != null) {
                original.put("resultSequence", Long.toString(result.sequence()));
                original.put("outcome", result.message().toolResult().orElseThrow().outcome().name());
                original.put("payloadRef", PublicContentCodec.toolResultPayload(result.message().toolResultPayload().orElseThrow()).digest());
            }
            var source = InternalMaterialCodec.encode(original, 16_384);
            cut.evidence.putIfAbsent(source.digest(), source.bytes());
            Instant observed = session.committedAt.get(result == null ? proposal.getValue().sequence() : result.sequence());
            var evidence = EffectEvidence.of(op, kind, knowledge, dispatch, basis, List.of(source.digest()), observed);
            var encoded = PublicContentCodec.effectEvidence(evidence);
            var materialRef = PublicMaterialRef.of(encoded.digest(), PublicMaterialRef.Kind.EFFECT_EVIDENCE, encoded.bytes().length);
            retain(cut, materialRef, encoded.bytes(), PublicContent.EffectEvidence.of(materialRef, evidence));
            effects.add(EffectObservation.of(op, cut.readCut.revision(), kind, knowledge, dispatch, List.of(encoded.digest())));
        }
        return new Projection(List.copyOf(outputs), List.copyOf(effects), partial);
    }

    private TurnView summary(AgentSession.TurnEntry turn, Cut cut, Projection projection, String outputRef, String effectRef) {
        TurnRef ref = TurnRef.of(session.publicRef, turn.turnRef().turnId());
        List<OutputRef> outputs = projection.outputs;
        List<EffectObservation> effects = projection.effects;
        boolean partial = projection.partial;
        var binding = turn.executionId == null ? TurnView.Binding.unbound()
            : TurnView.Binding.bound(turn.boundAt, turn.historyHead, TurnView.ExecutionRef.local(turn.executionId));
        TurnView.Progress progress;
        if (turn.status.terminal()) {
            var reason = turn.status == TurnStatus.SUCCEEDED ? TurnView.Termination.Reason.COMPLETED
                : turn.status == TurnStatus.CANCELLED ? TurnView.Termination.Reason.CANCELLED
                : turn.outcome.failureCode().filter(v -> v.contains("deadline")).isPresent()
                    ? TurnView.Termination.Reason.DEADLINE_EXCEEDED : TurnView.Termination.Reason.FAILED;
            progress = TurnView.Progress.terminal(TurnView.Termination.of(reason, turn.outcome.finishedAt(), turn.outcome.failureCode(), Optional.empty()));
        } else progress = turn.outcome!=null ? TurnView.Progress.blocked("CHILD_WORK_UNSETTLED") : turn.executionId == null ? TurnView.Progress.queued() : TurnView.Progress.running();
        long applied = effects.stream().filter(e -> e.effectKnowledge() == EffectObservation.EffectKnowledge.APPLIED).count();
        long notApplied = effects.stream().filter(e -> e.effectKnowledge() == EffectObservation.EffectKnowledge.NOT_APPLIED).count();
        return TurnView.of(ref, turn.receipt.commandRef(), cut.readCut.revision(),
            turn.receipt.acceptedAt(), binding, progress, TurnView.OutputCollection.of(outputs.size(), outputRef),
            TurnView.EffectCollection.of(partial ? TurnView.EffectCollection.Coverage.PARTIAL : TurnView.EffectCollection.Coverage.COMPLETE,
                applied, notApplied, effects.size() - applied - notApplied, 0, effectRef),
            TurnView.Verification.notRequested(), TurnView.Delivery.notRequested());
    }

    private long collectionMaxAge() { return session.profile.value().limits().observation().snapshotMaxAgeSeconds(); }
    private String collection(TurnRef turn, byte family, String run, long head, Cut staging, List<?> items) {
        return collectionCursors.encode(turn, collectionCursors.capture(family, run, staging.readCut, head,
            staging.expires, items.size(), collectionDigest(family, items)));
    }
    private Reconstructed reconstruct(TurnRef target, String token, byte family) {
        LocalCollectionCursor.Value cursor = collectionCursors.read(target, token, family);
        AgentSession.TurnEntry turn = requireTurn(target);
        if (!collectionCursors.originalRun(cursor, turn.executionId) || cursor.revision() > session.revision
                || cursor.head() > session.historyHead) throw sourceUnavailable();
        if (!cursor.expiresAt().isAfter(session.now())) throw LocalSessionAccess.readFailure("CURSOR_EXPIRED");
        Cut staging = new Cut(collectionCursors.cut(cursor), "", cursor.expiresAt());
        Projection projection = project(turn, cursor.bound() ? turn.executionId : null, cursor.head(), staging);
        List<?> items = family == LocalCollectionCursor.OUTPUTS ? projection.outputs : projection.effects;
        if (items.size() != cursor.count() || !MessageDigest.isEqual(cursor.collectionDigest(), collectionDigest(family, items)))
            throw sourceUnavailable();
        return new Reconstructed(cursor, staging, projection);
    }
    private Optional<String> next(TurnRef turn, LocalCollectionCursor.Value original, int items) {
        int offset = original.offset() + items;
        return offset < original.count() ? Optional.of(collectionCursors.encode(turn, original.at(offset))) : Optional.empty();
    }
    private static <T> List<T> slice(List<T> values, int offset) {
        return List.copyOf(values.subList(offset, Math.min(values.size(), offset + 100)));
    }
    // This digest authenticates ordered membership, not a new material or per-poll retained root.
    private static byte[] collectionDigest(byte family, List<?> items) {
        MessageDigest hash = LocalCollectionCursor.digest();
        hash.update("cfa.local.collection-members/1".getBytes(StandardCharsets.UTF_8));
        hash.update(family); hash.update(ByteBuffer.allocate(4).putInt(items.size()).array());
        for (Object item : items) {
            Map<String,Object> value = new LinkedHashMap<>();
            if (item instanceof OutputRef output) {
                value.put("id", output.outputId()); value.put("kind", output.kind().name());
                value.put("content", output.contentRef()); value.put("bytes", Long.toString(output.byteLength()));
                value.put("mediaType", output.mediaType());
            } else if (item instanceof EffectObservation effect) {
                value.put("scope", effect.operationRef().scope()); value.put("id", effect.operationRef().operationId());
                value.put("revision", Long.toString(effect.revision())); value.put("kind", effect.effectKind().name());
                value.put("knowledge", effect.effectKnowledge().name()); value.put("dispatch", effect.dispatchKnowledge().name());
                value.put("evidence", effect.evidenceRefs());
            } else throw new IllegalStateException("Unsupported Local collection member");
            byte[] bytes = InternalMaterialCodec.encode(value, 16_384).bytes();
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); hash.update(bytes);
        }
        return hash.digest();
    }
    private void publishMaterials(Cut staging) {
        materials.putAll(staging.materials); session.privateEvidence.putAll(staging.evidence);
    }
    private static RuntimeException sourceUnavailable() { return LocalSessionAccess.readFailure("OBSERVATION_UNAVAILABLE"); }
    RetentionCounts retentionCounts() { return new RetentionCounts(cuts.size(), tokens.size(), materials.size(), session.privateEvidence.size()); }
    record RetentionCounts(int snapshots, int cachedPages, int materials, int privateEvidence) {}
    private record Projection(List<OutputRef> outputs, List<EffectObservation> effects, boolean partial) {}
    private record Reconstructed(LocalCollectionCursor.Value cursor, Cut staging, Projection projection) {}

    private String pages(Cut cut, String kind, TurnRef turn, List<?> entries) {
        int count = Math.max(1, (entries.size() + 99) / 100);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) ids.add(cursor(pageFamily(kind), 0, cut.expires, turn == null ? cut.snapshotId : turn.turnId()));
        for (int i = 0; i < count; i++) {
            List<?> page = List.copyOf(entries.subList(Math.min(i * 100, entries.size()), Math.min((i + 1) * 100, entries.size())));
            cut.pages.put(ids.get(i), new Token(cut, kind, turn, ids.get(0), page,
                i + 1 < count ? Optional.of(ids.get(i + 1)) : Optional.empty(), -1, cut.expires));
        }
        return ids.get(0);
    }
    OutputPage outputs(TurnRef turn, String token, PageReadLimits bounds) {
        if (LocalCollectionCursor.recognizes(token)) {
            Reconstructed original = reconstruct(turn, token, LocalCollectionCursor.OUTPUTS);
            List<OutputRef> items = slice(original.projection.outputs, original.cursor.offset());
            OutputPage page = OutputPage.of(collectionCursors.encode(turn, original.cursor.at(0)), original.staging.readCut,
                items, next(turn, original.cursor, items.size()));
            requireBounds(items.size(), SessionObservationCodec.encode(page).byteLength(), bounds);
            publishMaterials(original.staging);
            return page;
        }
        Token p = token(token, "outputs", turn.turnId()); requireTurnPage(turn, p);
        var value = OutputPage.of(p.collection, p.cut.readCut, cast(p.items), p.next);
        requireBounds(p.items.size(), SessionObservationCodec.encode(value).byteLength(), bounds); return value;
    }
    EffectPage effects(TurnRef turn, String token, PageReadLimits bounds) {
        if (LocalCollectionCursor.recognizes(token)) {
            Reconstructed original = reconstruct(turn, token, LocalCollectionCursor.EFFECTS);
            List<EffectObservation> items = slice(original.projection.effects, original.cursor.offset());
            EffectPage page = EffectPage.of(collectionCursors.encode(turn, original.cursor.at(0)), original.staging.readCut,
                items, next(turn, original.cursor, items.size()));
            requireBounds(items.size(), SessionObservationCodec.encode(page).byteLength(), bounds);
            publishMaterials(original.staging);
            return page;
        }
        Token p = token(token, "effects", turn.turnId()); requireTurnPage(turn, p);
        var value = EffectPage.of(p.collection, p.cut.readCut, cast(p.items), p.next);
        requireBounds(p.items.size(), SessionObservationCodec.encode(value).byteLength(), bounds); return value;
    }
    SnapshotPage snapshotPage(String snapshot, String token) {
        Token p = token(token, null, snapshot);
        if (p.cut == null || !p.cut.snapshotId.equals(snapshot)) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        return switch (p.kind) {
            case "commands" -> SnapshotPage.Commands.of(snapshot, p.cut.readCut, cast(p.items), p.next);
            case "turns" -> SnapshotPage.Turns.of(snapshot, p.cut.readCut, cast(p.items), p.next);
            case "interactions" -> SnapshotPage.Interactions.of(snapshot, p.cut.readCut, List.of(), p.next);
            default -> throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        };
    }
    EventPage events(String token, PageReadLimits bounds) {
        long sequence = verifyCursor(token, (byte) 1, "");
        if (sequence < 0 || sequence > session.events.size()) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        List<SessionEvent> values = new ArrayList<>();
        int end = Math.min(session.events.size(), Math.toIntExact(sequence) + 100);
        for (int index = Math.toIntExact(sequence); index < end; index++) {
            var event = session.events.get(index);
            var kind = event.type().equals("command.accepted") || event.type().equals("turn.accepted")
                ? SessionEvent.Kind.COMMAND_ADMITTED
                : event.type().equals("command.disposition") ? SessionEvent.Kind.CONTROL_OBSERVED
                : event.turnId().isEmpty() ? SessionEvent.Kind.SESSION_BOUNDARY
                : SessionEvent.Kind.TURN_OBSERVED;
            var subject = event.command().isPresent()
                ? SessionEvent.Subject.command(event.command().get().receipt().commandRef())
                : event.turnId().isEmpty() ? SessionEvent.Subject.session(session.publicRef)
                : SessionEvent.Subject.turn(TurnRef.of(session.publicRef, event.turnId()));
            values.add(SessionEvent.of(event.sequence(), event.sequence(), kind, subject, "observation_" + event.sequence()));
        }
        EventPage value = EventPage.of(session.publicRef, view, readCut(), values, eventToken(end, session.now()), end);
        requireBounds(values.size(), SessionObservationCodec.encode(value).byteLength(), bounds);
        return value;
    }
    private String eventToken(long sequence, Instant now) {
        return cursor((byte) 1, sequence, now.plusSeconds(300), "");
    }
    // Tokens authenticate the original Session, query family, position and expiry. Expiry remains
    // recognizable after cached page payloads are pruned, without accumulating token tombstones.
    private String cursor(byte kind, long sequence, Instant expires, String target) {
        byte[] nonce = new byte[16]; random.nextBytes(nonce);
        byte[] body = ByteBuffer.allocate(TOKEN_BODY_BYTES).put(kind).putLong(sequence)
            .putLong(expires.getEpochSecond()).putInt(expires.getNano()).put(nonce).array();
        return "lc_" + Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteBuffer.allocate(TOKEN_BODY_BYTES + TOKEN_SIGNATURE_BYTES).put(body).put(sign(body, target)).array());
    }
    private long verifyCursor(String token, byte kind, String target) {
        if (token == null || token.length() != 95 || !token.startsWith("lc_"))
            throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        byte[] packet;
        try { packet = Base64.getUrlDecoder().decode(token.substring(3)); }
        catch (IllegalArgumentException invalid) { throw LocalSessionAccess.readFailure("INVALID_CURSOR"); }
        if (packet.length != TOKEN_BODY_BYTES + TOKEN_SIGNATURE_BYTES
                || !token.substring(3).equals(Base64.getUrlEncoder().withoutPadding().encodeToString(packet)))
            throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        byte[] body = Arrays.copyOf(packet, TOKEN_BODY_BYTES);
        if (!MessageDigest.isEqual(sign(body, target), Arrays.copyOfRange(packet, TOKEN_BODY_BYTES, packet.length)))
            throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        ByteBuffer fields = ByteBuffer.wrap(body);
        if (fields.get() != kind) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        long sequence = fields.getLong();
        Instant expires = Instant.ofEpochSecond(fields.getLong(), fields.getInt());
        if (!expires.isAfter(session.now())) throw LocalSessionAccess.readFailure("CURSOR_EXPIRED");
        return sequence;
    }
    private byte[] sign(byte[] body, String target) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(tokenKey, "HmacSHA256"));
            mac.update(session.publicRef.scope().getBytes(StandardCharsets.UTF_8)); mac.update((byte) 0);
            mac.update(view.getBytes(StandardCharsets.UTF_8)); mac.update((byte) 0);
            mac.update(target.getBytes(StandardCharsets.UTF_8)); mac.update((byte) 0);
            return mac.doFinal(body);
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Local cursor authentication unavailable", unavailable);
        }
    }
    private void requireTurnPage(TurnRef turn, Token p) {
        if (!turn.equals(p.turn)) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
    }
    private static byte pageFamily(String kind) {
        if ("outputs".equals(kind)) return 2;
        if ("effects".equals(kind)) return 3;
        return 4;
    }
    private Token token(String id, String kind, String target) {
        verifyCursor(id, pageFamily(kind), target);
        Token p = tokens.get(id);
        if (p == null) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        if (!p.expires.isAfter(session.now())) throw LocalSessionAccess.readFailure("CURSOR_EXPIRED");
        if (kind != null && !kind.equals(p.kind)) throw LocalSessionAccess.readFailure("INVALID_CURSOR");
        return p;
    }
    private void expire(Instant now) {
        cuts.values().removeIf(c -> !c.expires.isAfter(now));
        // Authenticated expiry remains verifiable independently of retained page payloads.
        tokens.values().removeIf(p -> !p.expires.isAfter(now));
    }
    private void requireBounds(int size, int bytes, PageReadLimits bounds) {
        if (bytes > bounds.maxBytes()) throw ReadFailure.of(ReadFailure.Reason.BYTE_LIMIT);
        if (size > bounds.maxItems()) throw ReadFailure.of(ReadFailure.Reason.ITEM_LIMIT);
    }
    @SuppressWarnings("unchecked") private static <T> List<T> cast(List<?> value) { return (List<T>) value; }
    private void retain(Cut cut, PublicMaterialRef ref, byte[] bytes, PublicContent value) {
        Material existing = materials.get(ref.digest());
        if (existing == null) existing = cut.materials.putIfAbsent(ref.digest(), new Material(ref, bytes.clone(), value));
        if (existing != null && (!existing.ref.kind().equals(ref.kind()) || !Arrays.equals(existing.bytes, bytes)))
            throw new IllegalStateException("Material identity collision");
    }
    byte[] bytes(String digest) {
        return bytes(digest, () -> {});
    }
    byte[] bytes(String digest, Runnable readAuthority) {
        Material retained;
        LocalContextOperations context;
        synchronized (session.lock) {
            readAuthority.run();
            retained = materials.get(digest);
            context = session.contextWork;
        }
        if (retained != null) {
            try { return retained.bytes.clone(); }
            finally {
                synchronized (session.lock) {
                    readAuthority.run();
                    if (materials.get(digest) != retained) throw LocalSessionAccess.readFailure("NOT_FOUND");
                }
            }
        }
        if (context != null) {
            var material = context.material(digest, () -> {
                readAuthority.run();
                if (session.contextWork != context) throw LocalSessionAccess.readFailure("OBSERVATION_UNAVAILABLE");
            });
            if (material.isPresent()) return material.orElseThrow();
        } else {
            synchronized (session.lock) { readAuthority.run(); }
        }
        throw LocalSessionAccess.readFailure("NOT_FOUND");
    }
    byte[] bytes(PublicMaterialRef ref) { return requireMaterial(ref).bytes.clone(); }
    PublicContent content(PublicMaterialRef ref, ContentReadOptions options) {
        Material material = requireMaterial(ref);
        if (material.bytes.length > options.maxBytes()) throw ReadFailure.of(ReadFailure.Reason.BYTE_LIMIT);
        return material.value;
    }
    private Material requireMaterial(PublicMaterialRef ref) {
        Material material = materials.get(ref.digest());
        if (material == null || material.ref.kind() != ref.kind()) throw LocalSessionAccess.readFailure("NOT_FOUND");
        if (ref.expectedByteLength().isPresent() && ref.expectedByteLength().getAsLong() != material.bytes.length)
            throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
        return material;
    }
    private record Material(PublicMaterialRef ref, byte[] bytes, PublicContent value) {}
    private record Token(Cut cut, String kind, TurnRef turn, String collection, List<?> items, Optional<String> next,
                         long sequence, Instant expires) {}
    private static final class Cut {
        final ReadCut readCut;
        final String snapshotId;
        final Instant expires;
        final Map<String,Token> pages = new LinkedHashMap<>();
        final Map<String,Material> materials = new LinkedHashMap<>();
        final Map<String,byte[]> evidence = new LinkedHashMap<>();
        List<CommandView> commands;
        List<TurnView> turns;
        SessionSnapshot snapshot;
        Cut(ReadCut readCut, String snapshotId, Instant expires) { this.readCut = readCut; this.snapshotId = snapshotId; this.expires = expires; }
    }
}
