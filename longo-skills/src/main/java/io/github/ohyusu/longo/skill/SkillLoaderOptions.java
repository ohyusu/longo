package io.github.ohyusu.longo.skill;

/**
 * Resource limits for loading an untrusted declarative skill package.
 */
public record SkillLoaderOptions(int maxSkillFileBytes, int maxPackageFiles, long maxPackageBytes) {
    /**
     * @param maxSkillFileBytes maximum bytes accepted for SKILL.md
     * @param maxPackageFiles maximum filesystem entries below the package root
     * @param maxPackageBytes maximum cumulative regular-file bytes
     */
    public SkillLoaderOptions {
        if (maxSkillFileBytes < 1 || maxSkillFileBytes > 16 * 1_048_576) {
            throw new IllegalArgumentException("maxSkillFileBytes must be in [1, 16 MiB]");
        }
        if (maxPackageFiles < 1 || maxPackageFiles > 10_000) {
            throw new IllegalArgumentException("maxPackageFiles must be in [1, 10000]");
        }
        if (maxPackageBytes < maxSkillFileBytes || maxPackageBytes > 256L * 1_048_576L) {
            throw new IllegalArgumentException("maxPackageBytes must cover SKILL.md and be at most 256 MiB");
        }
    }

    /**
     * @return conservative limits for ordinary declarative skill packages
     */
    public static SkillLoaderOptions defaults() {
        return new SkillLoaderOptions(1_048_576, 512, 64L * 1_048_576L);
    }
}
