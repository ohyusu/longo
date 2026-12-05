package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;

/** Exact schema/kind dispatch. No factory, class name or codec supplied by a caller is executed. @hidden */
public final class PreparedOperations {
    private PreparedOperations() {}
    public static PreparedOperation read(byte[] canonical, String expectedDigest) {
        return MaterialValues.read(canonical, expectedDigest, PreparedOperations::from);
    }
    private static PreparedOperation from(RawJsonValue input) {
        String schema = MaterialValues.discriminator(input, "schema");
        String kind = MaterialValues.discriminator(input, "kind");
        if (PreparedCall.SCHEMA.equals(schema) && kind.equals("PG_REFUND_EXACT")) return PreparedCall.from(input);
        if (PreparedBusinessOperation.SCHEMA.equals(schema) && PreparedBusinessOperation.KIND.equals(kind))
            return PreparedBusinessOperation.from(input);
        if (WorkspacePreparedValues.SCHEMA.equals(schema)) {
            return switch (kind) {
                case "WORKSPACE_MUTATION" -> PreparedWorkspaceMutation.from(input);
                case "WORKSPACE_COMMAND" -> PreparedWorkspaceCommand.from(input);
                default -> throw MaterialValues.invalid("prepared kind");
            };
        }
        throw MaterialValues.invalid("prepared schema/kind");
    }
}
