package io.github.ohyusu.longo.appserver.runtime;

import java.util.ArrayList;
import static io.github.ohyusu.longo.api.identity.ExactTextDigests.sha256;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Runtime-owned reusable approval grants. Session grants remain process-local;
 * an optional Host store persists distinct canonical-workspace project grants.
 * Clients may only accept an offer attached to an exact request.
 */
final class SessionApprovalGrants implements AutoCloseable {
    static final int MAX_GRANTS = 4_096;
    static final int MAX_SESSION_GRANTS = 64;
    /**
     * Project grants outlive a Runtime process, so a stricter Product
     * containment or write-policy contract must invalidate older grants.
     * Bumping this revision is intentionally a Product-owned migration, not a
     * Kernel policy epoch or a Durable schema change.
     */
    private static final String WORKSPACE_WRITE_AUTHORITY_CONTRACT =
            "compileflow.workspace-write-authority/v2/local-sandbox-by-default-v1";
    private final Map<String, Map<String, Grant>> sessions = new LinkedHashMap<>();
    private final ProjectApprovalGrantStore project;
    private int size;
    private boolean closed;

    SessionApprovalGrants() {
        this(null);
    }

    SessionApprovalGrants(ProjectApprovalGrantStore project) {
        if (project != null && !Objects
            .requireNonNull(project.namespace(), "project namespace")
            .matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Project approval namespace must be lowercase SHA-256");
        }
        this.project = project;
    }

    synchronized Offers offers(String sessionId, ApprovalRequest request) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(request, "request");
        if (closed || sessionId.isEmpty()) {
            return new Offers(null, null);
        }
        String tool = request.tool().name();
        String argumentsDigest =
                sha256(request.call().input().getClass().getSimpleName() + "\n" + request.call().input().raw());
        String authorityDigest = authorityDigest(request);
        final String kind;
        final String sessionLabel;
        final String projectLabel;
        final String suffix;
        if (isWorkspaceWrite(tool) && request.effectKind() == EffectKind.WRITE) {
            suffix = "authority/" + authorityDigest + "/tool/workspace-write";
            kind = "TOOL";
            sessionLabel = "All file changes in this Runtime Session";
            projectLabel = "All file changes in this canonical workspace";
        } else {
            suffix = "authority/" + authorityDigest + "/exact/" + tool + "/" + argumentsDigest;
            kind = "EXACT_CALL";
            sessionLabel = "This exact " + tool + " call in this Runtime Session";
            projectLabel = "This exact " + tool + " call in this canonical workspace";
        }
        String sessionKey = "compileflow/session-grant/v2/" + suffix;
        Offer sessionOffer = new Offer(sessionKey, "grant_" + sha256(sessionKey).substring(0, 32), kind, sessionLabel,
                Lifetime.RUNTIME_SESSION);
        Offer projectOffer = null;
        if (project != null) {
            String projectKey = "compileflow/project-grant/v2/" + project.namespace() + "/" + suffix;
            projectOffer = new Offer(projectKey, "grant_" + sha256(projectKey).substring(0, 32), kind, projectLabel,
                    Lifetime.PROJECT);
        }
        return new Offers(sessionOffer, projectOffer);
    }

    private static boolean isWorkspaceWrite(String tool) {
        return tool.equals("edit_file") || tool.equals("write_file") || tool.equals("apply_patch");
    }

    private static String authorityDigest(ApprovalRequest request) {
        String policy = request.policy();
        if (isWorkspaceWrite(request.tool().name()) && request.effectKind() == EffectKind.WRITE) {
            // The user selected the explicit cross-tool "all file changes" scope. Product policy owns
            // this family contract and must revise its policy identifier when the confined-write
            // authority changes. Binding the effect prevents a misclassified future request reusing it.
            return sha256(WORKSPACE_WRITE_AUTHORITY_CONTRACT + "\n" + policy + "\n" + request.effectKind().name());
        }
        // Exact-call grants additionally bind the complete Provider-visible and causal Tool contract.
        // A changed schema, description, effect, timeout, or execution-boundary policy cannot inherit
        // an authorization granted to the previous contract.
        return sha256(
                "compileflow/exact-call-approval-authority/v2\n" + policy + "\n"
                + AgentDefinitionDigests.tool(request.tool(), request.effectKind(), request.timeout()));
    }

    synchronized Optional<Lifetime> active(String sessionId, Offers offers) {
        Map<String, Grant> active = sessions.get(sessionId);
        if (!closed && active != null && offers.session() != null && active.containsKey(offers.session().key())) {
            return Optional.of(Lifetime.RUNTIME_SESSION);
        }
        if (!closed && project != null && offers.project() != null && project.contains(offers.project().key())) {
            return Optional.of(Lifetime.PROJECT);
        }
        return Optional.empty();
    }

    synchronized boolean canGrant(String sessionId, Offer offer) {
        if (closed) {
            return false;
        }
        if (offer.lifetime() == Lifetime.PROJECT) {
            if (project == null) {
                return false;
            }
            List<ProjectApprovalGrantStore.Grant> grants = project.list();
            return grants.stream().anyMatch(grant -> grant.key().equals(offer.key()))
                    || grants.size() < ProjectApprovalGrantStore.MAX_GRANTS;
        }
        Map<String, Grant> active = sessions.get(sessionId);
        return (active != null && active.containsKey(offer.key()))
                || (size < MAX_GRANTS && (active == null || active.size() < MAX_SESSION_GRANTS));
    }

    synchronized boolean grant(String sessionId, Offer offer, String actor, Instant grantedAt) {
        if (!canGrant(sessionId, offer)) {
            if (!closed && offer.lifetime() == Lifetime.PROJECT) {
                throw new ProjectApprovalGrantStore.CapacityExceededException();
            }
            throw new IllegalStateException("Reusable approval-grant capacity is exhausted");
        }
        if (offer.lifetime() == Lifetime.PROJECT) {
            return project.grant(
                    new ProjectApprovalGrantStore.Grant(offer.key(), offer.scopeId(),
                            ProjectApprovalGrantStore.Kind.valueOf(offer.kind()), offer.label(),
                            Objects.requireNonNull(actor, "actor"), Objects.requireNonNull(grantedAt, "grantedAt")));
        }
        Map<String, Grant> active = sessions.computeIfAbsent(sessionId, ignored -> new LinkedHashMap<>());
        if (!active.containsKey(offer.key())) {
            active.put(offer.key(),
                    new Grant(offer.scopeId(), offer.kind(), offer.label(), Objects.requireNonNull(actor, "actor"),
                            Objects.requireNonNull(grantedAt, "grantedAt"), Lifetime.RUNTIME_SESSION));
            size++;
            return true;
        }
        return false;
    }

    synchronized List<Grant> list(String sessionId) {
        Map<String, Grant> active = sessions.get(Objects.requireNonNull(sessionId, "sessionId"));
        ArrayList<Grant> combined = new ArrayList<>();
        if (active != null) {
            combined.addAll(active.values());
        }
        if (project != null) {
            List<ProjectApprovalGrantStore.Grant> durable = project.list();
            if (durable.size() > ProjectApprovalGrantStore.MAX_GRANTS) {
                throw new IllegalStateException("Project approval store exceeded its bounded capacity");
            }
            durable.forEach(grant -> combined.add(
                    new Grant(grant.scopeId(), grant.kind().name(), grant.label(), grant.actor(), grant.grantedAt(),
                            Lifetime.PROJECT)));
        }
        return List.copyOf(combined);
    }

    synchronized boolean revoke(String sessionId, String scopeId) {
        Map<String, Grant> active = sessions.get(Objects.requireNonNull(sessionId, "sessionId"));
        if (active == null) {
            return project != null && project.revoke(scopeId);
        }
        String key = active
            .entrySet()
            .stream()
            .filter(entry -> entry.getValue().scopeId().equals(scopeId))
            .map(Map.Entry::getKey)
            .findFirst()
            .orElse(null);
        if (key == null) {
            return project != null && project.revoke(scopeId);
        }
        active.remove(key);
        size--;
        if (active.isEmpty()) {
            sessions.remove(sessionId);
        }
        return true;
    }

    @Override
    public synchronized void close() {
        closed = true;
        sessions.clear();
        size = 0;
        if (project != null) {
            project.close();
        }
    }

    enum Lifetime {
        RUNTIME_SESSION,
        PROJECT
    }

    record Offers(Offer session, Offer project) {
        Offer forScope(AppProtocol.ApprovalScope scope) {
            return switch (Objects.requireNonNull(scope, "scope")) {
                case ONCE -> null;
                case SESSION -> session;
                case PROJECT -> project;
            };
        }
    }

    record Offer(String key, String scopeId, String kind, String label, Lifetime lifetime) {
        Offer {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(scopeId, "scopeId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(lifetime, "lifetime");
        }
    }

    record Grant(String scopeId, String kind, String label, String actor, Instant grantedAt, Lifetime lifetime) {}

}
