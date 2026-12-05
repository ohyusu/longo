package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.skill.*;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Owns only the new private directory restored from immutable retained bytes. */
final class RestoredSkillPublication implements AutoCloseable {
    private final Path directory;
    private final SkillContextContributor contributor;
    private RestoredSkillPublication(Path directory,SkillContextContributor contributor) {
        this.directory=directory;this.contributor=contributor;
    }
    static RestoredSkillPublication open(SkillPublicationInputs inputs) {
        Path root=null;
        try {
            try { root=Files.createTempDirectory("longo-reviewed-skills-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
            catch(UnsupportedOperationException unsupported) { root=Files.createTempDirectory("longo-reviewed-skills-"); }
            SkillSnapshot snapshot=inputs.snapshot(); Map<String,byte[]> chunks=snapshot.content(); List<AgentSkill> loaded=new ArrayList<>();
            for(var revision:snapshot.revisions()) {
                Path packageRoot=Files.createDirectory(root.resolve(revision.name()));
                for(var file:snapshot.files(revision.name())) {
                    Path destination=packageRoot.resolve(file.path()).normalize();
                    if(!destination.startsWith(packageRoot)) throw new IOException("Skill path escapes package");
                    Files.createDirectories(destination.getParent());
                    try(var output=Files.newOutputStream(destination,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                        for(var chunk:file.chunks()) output.write(chunks.get(chunk.digest()));
                    }
                }
                AgentSkill skill=new SkillLoader().load(packageRoot);
                if(!skill.name().equals(revision.name()) || !skill.version().equals(revision.version())
                        || !skill.packageDigest().equals(revision.packageDigest())) throw new IOException("Restored Skill differs from snapshot");
                loaded.add(skill);
            }
            return new RestoredSkillPublication(root,new SkillCatalog(loaded).activate(snapshot.activeNames()));
        } catch(IOException|RuntimeException|Error failure) {
            if(root!=null) try { delete(root); } catch(IOException cleanup) { failure.addSuppressed(cleanup); }
            throw new IllegalStateException("Could not restore exact reviewed Skill publication",failure);
        }
    }
    SkillContextContributor contributor() { return contributor; }
    Path directory() { return directory; }
    @Override public synchronized void close() throws IOException { delete(directory); }
    private static void delete(Path root) throws IOException {
        if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS)) return;
        try(var files=Files.walk(root)) { for(Path path:files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
    }
}
