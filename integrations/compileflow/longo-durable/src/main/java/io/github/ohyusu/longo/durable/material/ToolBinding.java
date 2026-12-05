package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;

/**
 * A published tool binding selected by its material kind.
 * @hidden
 */
public sealed interface ToolBinding permits PgWriteToolBinding, ReadToolBinding, WorkspaceToolBinding, BusinessToolBinding {
    String kind();
}
