import io.github.ohyusu.longo.service.application.ManagedApplications;
import example.research.ResearchManagedFactory;
import java.nio.file.Path;

/** Source-launcher probe: adds no artifact to the original ordered runtime classpath. */
public final class ReleaseClosureProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !System.getProperty("java.class.path").equals(args[2])) {
            throw new IllegalStateException("EXACT_INSTALLED_CLASSPATH_REQUIRED");
        }
        try {
            ManagedApplications.load(new ResearchManagedFactory(), Path.of(args[0]));
        } catch (IllegalArgumentException rejected) {
            if (!args[1].equals("MISMATCH") ||
                    !"Release classpath order or complete bytes differ".equals(rejected.getMessage())) {
                throw rejected;
            }
            System.out.println("RELEASE_CLOSURE_MISMATCH");
            return;
        }
        if (!args[1].equals("MATCH")) throw new IllegalStateException("OLD_RELEASE_ACCEPTED_BY_WRONG_BINARY");
        System.out.println("RELEASE_CLOSURE_MATCH");
    }
}
