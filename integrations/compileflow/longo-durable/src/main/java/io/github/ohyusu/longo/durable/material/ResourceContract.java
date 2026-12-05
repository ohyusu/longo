package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;

/**
 * A published resource contract selected by its material kind.
 * @hidden
 */
public sealed interface ResourceContract permits PgResourceContract, ReadResourceContract, WorkspaceResourceContract, BusinessResourceContract {
    String kind();
}
