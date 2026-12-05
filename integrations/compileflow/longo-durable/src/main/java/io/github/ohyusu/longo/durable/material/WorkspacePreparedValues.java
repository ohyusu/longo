package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

final class WorkspacePreparedValues {
    static final String SCHEMA = "cfa.prepared-workspace-operation/1";
    static final String RECOVERY = "OBSERVE_ORIGINAL_ATTEMPT";
    private WorkspacePreparedValues() {}

    static void source(PreparedOperationSource source, WorkspaceTarget target) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        MaterialValues.same(source.turnRef().sessionRef(), target.sessionRef(), "workspace owner");
        if (source.sourceInput().content().byteLength() > 1024 * 1024) throw MaterialValues.invalid("source input size");
    }

    /** Portable literal segments only. Actual symlinks, root identity and permissions require the resource adapter. */
    static String path(String value, boolean rootAllowed) {
        WireScalars.unicode(value, "workspace path", 4096);
        if (rootAllowed && value.equals(".")) return value;
        if (value.isEmpty() || value.indexOf('\0') >= 0 || value.indexOf('\\') >= 0
                || value.indexOf(':') >= 0) throw MaterialValues.invalid("workspace path");
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git"))
                throw MaterialValues.invalid("workspace path");
        }
        return value;
    }
}
