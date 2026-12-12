package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.producthost.evidence.ProductArtifactIngressStore;
import io.github.ohyusu.longo.producthost.evidence.ProductReviewReferenceResolver;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferenceCatalog;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves Product Prompt references without adding a second Agent runtime.
 */
public final class ProductPromptResolver {
    private static final String METADATA_PREFIX = "compileflow.product.prompt.";
    private final ProductWorkspaceReferenceCatalog workspace;
    private final Optional<ProductArtifactIngressStore> artifacts;
    private final Optional<ProductSkillRegistry> skills;
    private final Optional<ProductReviewReferenceResolver> reviews;

    public ProductPromptResolver(ProductWorkspaceReferenceCatalog workspace) {
        this(workspace, Optional.empty(), Optional.empty(), Optional.empty());
    }

    public ProductPromptResolver(ProductWorkspaceReferenceCatalog workspace,
            Optional<ProductArtifactIngressStore> artifacts) {
        this(workspace, artifacts, Optional.empty(), Optional.empty());
    }

    public ProductPromptResolver(ProductWorkspaceReferenceCatalog workspace,
            Optional<ProductArtifactIngressStore> artifacts, Optional<ProductSkillRegistry> skills) {
        this(workspace, artifacts, skills, Optional.empty());
    }

    public ProductPromptResolver(ProductWorkspaceReferenceCatalog workspace,
            Optional<ProductArtifactIngressStore> artifacts, Optional<ProductSkillRegistry> skills,
            Optional<ProductReviewReferenceResolver> reviews) {
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        this.skills = Objects.requireNonNull(skills, "skills");
        this.reviews = Objects.requireNonNull(reviews, "reviews");
    }

    public CodePromptResolution resolve(AppProtocol.ProductPromptSubmission submission) {
        return resolve(submission, "");
    }

    public CodePromptResolution resolve(AppProtocol.ProductPromptSubmission submission, String targetSessionId) {
        return resolve(submission, targetSessionId, true);
    }

    public CodePromptResolution resolve(AppProtocol.ProductPromptSubmission submission, String targetSessionId,
            boolean retainArtifacts) {
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(targetSessionId, "targetSessionId");
        Map<String, String> metadata = new LinkedHashMap<>();
        submission.metadata().forEach((key, value) -> {
            if (key.startsWith(METADATA_PREFIX)) {
                throw new IllegalArgumentException("Client prompt metadata cannot claim Java provenance");
            }
            metadata.put(key, value);
        });
        StringBuilder text = new StringBuilder();
        StringBuilder manifest = new StringBuilder();
        StringBuilder artifactManifest = new StringBuilder();
        LinkedHashSet<String> artifactContext = new LinkedHashSet<>();
        LinkedHashSet<String> skillContext = new LinkedHashSet<>();
        int references = 0;
        for (AppProtocol.ProductPromptPart part : submission.parts()) {
            if (part.kind() == AppProtocol.ProductPromptPartKind.TEXT) {
                text.append(part.text());
                continue;
            }
            references++;
            resolveReference(part, targetSessionId, text, manifest, artifactManifest, artifactContext, skillContext);
            if (text.length() > 524_288) {
                throw new IllegalArgumentException("Resolved prompt exceeds the Runtime content bound");
            }
        }
        for (AppProtocol.ProductPromptAttachment attachment : submission.attachments()) {
            ProductArtifactIngressStore.ResolvedArtifact resolved =
                    artifactStore().resolveAttachment(attachment, targetSessionId);
            addArtifact(resolved, text, artifactManifest, artifactContext);
        }
        if (references > 0) {
            metadata.put(METADATA_PREFIX + "reference-count", Integer.toString(references));
            metadata.put(METADATA_PREFIX + "reference-manifest-sha256", sha256(manifest.toString()));
        }
        if (!artifactContext.isEmpty()) {
            metadata.put(METADATA_PREFIX + "artifact-count", Integer.toString(artifactContext.size()));
            metadata.put(METADATA_PREFIX + "artifact-manifest-sha256", sha256(artifactManifest.toString()));
            metadata.put(ProductArtifactIngressStore.CONTEXT_METADATA, String.join(",", artifactContext));
        }
        if (!skillContext.isEmpty()) {
            skillRegistry().validateContextBindings(skillContext);
            metadata.put(METADATA_PREFIX + "skill-count", Integer.toString(skillContext.size()));
            metadata.put(ProductSkillRegistry.CONTEXT_METADATA, String.join(",", skillContext));
            metadata.put(METADATA_PREFIX + "skill-manifest-sha256", sha256(String.join("\n", skillContext)));
        }
        ProductPromptDisplayProjection.attach(metadata, submission);
        if (metadata.size() > 32) {
            throw new IllegalArgumentException("Prompt metadata leaves no room for Java provenance");
        }
        CodePromptResolution resolution = new CodePromptResolution(text.toString(), metadata);
        if (retainArtifacts && !artifactContext.isEmpty()) {
            artifactStore().retainForSubmission(artifactContext, targetSessionId);
        }
        return resolution;
    }

    private void resolveReference(AppProtocol.ProductPromptPart part, String targetSessionId, StringBuilder text,
            StringBuilder manifest, StringBuilder artifactManifest, Set<String> artifactContext,
            Set<String> skillContext) {
        requireSafeToken(part.referenceId(), "referenceId", 256);
        switch (part.referenceType()) {
            case "file" -> {
                exactAttributes(part, Set.of("path"));
                ProductWorkspaceReferenceCatalog.ResolvedWorkspaceReference ref = workspace.resolve(AppProtocol.WorkspaceReferenceKind.FILE,
                        part.attributes().get("path"), part.referenceId());
                text.append("@file:").append(ref.path());
                manifest(manifest, part.referenceType(), ref.path(), ref.digest(),
                        Long.toString(ref.bytes()) + ':' + ref.coverage());
            }
            case "directory" -> {
                exactAttributes(part, Set.of("path"));
                ProductWorkspaceReferenceCatalog.ResolvedWorkspaceReference ref = workspace.resolve(AppProtocol.WorkspaceReferenceKind.DIRECTORY,
                        part.attributes().get("path"), part.referenceId());
                text.append("@directory:").append(ref.path());
                manifest(manifest, part.referenceType(), ref.path(), ref.digest(),
                        "catalog:" + ref.coverage() + ':' + String.join(",", ref.reasons()));
            }
            case "review-comment" -> {
                canonicalReviewAttributes(part);
                String runId = part.attributes().get("runId");
                String patchDigest = requireDigest(part.attributes().get("patchDigest"), "patchDigest");
                String side = part.attributes().get("side");
                if (!side.equals("old") && !side.equals("new")) {
                    throw new IllegalArgumentException("Review reference side must be old or new");
                }
                int line = positiveLine(part.attributes().get("line"));
                String endSide = part.attributes().getOrDefault("endSide", side);
                if (!endSide.equals("old") && !endSide.equals("new")) {
                    throw new IllegalArgumentException("Review reference end side must be old or new");
                }
                int endLine = positiveLine(part.attributes().getOrDefault("endLine", Integer.toString(line)));
                String comment = safeInlineContent(part.attributes().get("text"), "review text", 4_096);
                ProductReviewReferenceResolver.ResolvedReviewReference ref = reviewResolver()
                    .resolve(targetSessionId, runId, part.attributes().get("file"), patchDigest, side, line, endSide,
                            endLine);
                text
                    .append("@review:")
                    .append(ref.runId())
                    .append(':')
                    .append(ref.patchDigest())
                    .append(':')
                    .append(ref.path())
                    .append(':')
                    .append(side)
                    .append(':')
                    .append(line);
                if (!endSide.equals(side) || endLine != line) {
                    text.append('-').append(endSide).append(':').append(endLine);
                }
                if (!comment.isBlank()) {
                    text.append("[").append(comment).append(']');
                }
                text.append(ref.context());
                manifest(manifest, part.referenceType(), ref.path(), ref.patchDigest(),
                        ref.runId() + ':' + side + ':' + line + '-' + endSide + ':' + endLine);
            }
            case "diff" -> {
                exactAttributes(part, Set.of("changeSetId"));
                String digest = requireDigest(part.attributes().get("changeSetId"), "changeSetId");
                text.append("@diff:").append(digest);
                manifest(manifest, part.referenceType(), "", digest, "");
            }
            case "artifact" -> {
                exactAttributes(part, Set.of("uri"));
                String uri = Objects.requireNonNull(part.attributes().get("uri"), "uri");
                ProductArtifactIngressStore.ResolvedArtifact resolved =
                        artifactStore().resolveReference(uri, targetSessionId);
                if (!part.referenceId().equals(resolved.id())) {
                    throw new IllegalArgumentException("Product artifact reference identity is inconsistent");
                }
                addArtifact(resolved, text, artifactManifest, artifactContext);
                manifest(manifest, part.referenceType(), uri, resolved.sha256(), Long.toString(resolved.bytes()));
            }
            case "skill" -> {
                exactAttributes(part, Set.of("skillId"));
                String skillId = part.attributes().get("skillId");
                ProductSkillRegistry.ResolvedSkill resolved = skillRegistry().resolve(skillId, part.referenceId());
                if (!skillContext.add(resolved.binding())) {
                    throw new IllegalArgumentException("Product prompt contains a duplicate Agent Skill");
                }
                text.append("@skill:").append(resolved.name());
                manifest(manifest, part.referenceType(), resolved.name(), resolved.packageDigest(), resolved.version());
            }
            case "symbol", "diagnostic" -> throw new UnsupportedOperationException(
                    "Reference type requires a Java-owned catalog that is not yet advertised: " + part.referenceType());
            default -> throw new IllegalArgumentException(
                    "Unsupported Product Prompt reference type: " + part.referenceType());
        }
    }

    private ProductArtifactIngressStore artifactStore() {
        return artifacts.orElseThrow(() -> new UnsupportedOperationException(
                "Product artifact ingress is not safely configured"));
    }

    private ProductSkillRegistry skillRegistry() {
        return skills.orElseThrow(() -> new UnsupportedOperationException(
                "Agent Skill discovery is not safely configured"));
    }

    private ProductReviewReferenceResolver reviewResolver() {
        return reviews.orElseThrow(() -> new UnsupportedOperationException(
                "Review references require owner-private retained Diff evidence"));
    }

    private static void addArtifact(ProductArtifactIngressStore.ResolvedArtifact artifact, StringBuilder text,
            StringBuilder manifest, Set<String> context) {
        String binding = artifact.uri() + '#' + artifact.sha256();
        if (!context.add(binding)) {
            throw new IllegalArgumentException("Product prompt contains a duplicate artifact");
        }
        text
            .append("\n@attachment:")
            .append(artifact.uri())
            .append(" [")
            .append(artifact.label().replace(']', '）'))
            .append(']');
        manifest(manifest, artifact.kind(), artifact.uri(), artifact.sha256(),
                artifact.bytes() + ":" + artifact.scope() + ":" + artifact.sessionId() + ":" + artifact.expiresAt());
    }

    private static void exactAttributes(AppProtocol.ProductPromptPart part, Set<String> expected) {
        if (!part.attributes().keySet().equals(expected)) {
            throw new IllegalArgumentException(part.referenceType() + " reference attributes are not canonical");
        }
    }

    private static void canonicalReviewAttributes(AppProtocol.ProductPromptPart part) {
        Set<String> ranged = Set.of("runId", "patchDigest", "file", "side", "line", "endSide", "endLine", "text");
        if (!part.attributes().keySet().equals(ranged)) {
            throw new IllegalArgumentException("review-comment reference attributes are not canonical");
        }
    }

    private static void manifest(StringBuilder target, String kind, String identity, String digest, String detail) {
        target
            .append(kind)
            .append('\0')
            .append(identity)
            .append('\0')
            .append(digest)
            .append('\0')
            .append(detail)
            .append('\n');
    }

    private static String requireDigest(String value, String name) {
        String exact = Objects.requireNonNull(value, name);
        if (!exact.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException(name + " must be one SHA-256 digest");
        }
        return exact;
    }

    private static int positiveLine(String value) {
        try {
            int line = Integer.parseInt(Objects.requireNonNull(value, "line"));
            if (line < 1) {
                throw new NumberFormatException();
            }
            return line;
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Review reference line must be positive", failure);
        }
    }

    private static String safeInlineContent(String value, String name, int maximum) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.length() > maximum
                || exact
                    .codePoints()
                    .anyMatch(codePoint -> Character.isISOControl(codePoint) && codePoint != '\n' && codePoint != '\t')) {
            throw new IllegalArgumentException(name + " is not display-safe");
        }
        return exact.replace(']', '）');
    }

    private static void requireSafeToken(String value, String name, int maximum) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.isBlank() || exact.length() > maximum
                || exact
                    .codePoints()
                    .anyMatch(codePoint -> Character.isISOControl(codePoint)
                            || Character.getType(codePoint) == Character.FORMAT)) {
            throw new IllegalArgumentException(name + " is not a safe token");
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
