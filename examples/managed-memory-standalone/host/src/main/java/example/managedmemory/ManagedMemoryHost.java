package example.managedmemory;

import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.nio.file.Path;
import java.util.Arrays;

/** Small application main using the existing author and existing strict host configuration. */
public final class ManagedMemoryHost {
    private ManagedMemoryHost() {}
    public static void main(String[] args) {
        if (args.length < 3) throw new IllegalArgumentException("EVIDENCE_DIRECTORY prepare|inspect|serve-memory ARGUMENTS");
        ManagedApplications.run(Arrays.copyOfRange(args, 1, args.length), new MemoryApplicationFactory(Path.of(args[0])));
    }
}
