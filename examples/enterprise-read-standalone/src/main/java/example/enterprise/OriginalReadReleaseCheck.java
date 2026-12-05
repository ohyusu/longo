package example.enterprise;

import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.nio.file.Path;

/** Checks exact original application artifacts before opening any live reader or resolving credentials. */
public final class OriginalReadReleaseCheck {
    private OriginalReadReleaseCheck() { }
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !java.util.Set.of("accept", "reject").contains(args[0])) throw new IllegalArgumentException("Expected accept|reject original-bundle");
        boolean accepted;
        try { ManagedApplications.load(new EnterpriseReadFactory(), Path.of(args[1])); accepted = true; }
        catch (IllegalArgumentException originalMismatch) { accepted = false; }
        if (accepted != args[0].equals("accept")) throw new IllegalStateException("Original ordered artifact check differed");
        System.out.println(accepted ? "ORIGINAL_RELEASE_ACCEPTED_NO_LIVE_HANDLES" : "CHANGED_ARTIFACT_REJECTED_NO_LATEST_FALLBACK");
    }
}
