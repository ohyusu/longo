package io.github.ohyusu.longo.diagnostics;

import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import java.nio.file.*;
import java.io.InputStream;
import java.util.Map;

/** Minimal offline command: original sensitive file and separately retained SHA-256 receipt. */
public final class OfflineReplayMain {
    private OfflineReplayMain() {}
    /**
     * Verifies a private bundle and prints a fixed provider-reduction report.
     * @param args sensitive file path followed by the separately retained SHA-256 receipt
     * @throws Exception if the file, runtime identity or recorded material cannot be verified
     */
    public static void main(String[] args) throws Exception {
        if(args.length!=2)throw new IllegalArgumentException("Usage: OfflineReplayMain sensitive.json sha256:digest");
        Path path=Path.of(args[0]);
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("Regular replay file required");
        byte[] bytes;
        try(InputStream in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            bytes=in.readNBytes(DiagnosticValues.MAX_BYTES+1);
        }
        if(bytes.length>DiagnosticValues.MAX_BYTES)throw DiagnosticValues.invalid();
        var report=OfflineProviderReplay.verify(bytes,args[1]);
        System.out.write(DiagnosticValues.encode(Map.of("schema","longo.provider-replay-report/v1",
                "observations",Integer.toString(report.observations()),"rejected",Integer.toString(report.rejected()),
                "toolBatches",Integer.toString(report.toolBatches()),"finalCandidates",Integer.toString(report.finalCandidates()),
                "result","RECORDED_REDUCTIONS_MATCH","provenance","NOT_AUTHENTICATED","externalEffectsDispatched",false)));
        System.out.println();
    }
}
