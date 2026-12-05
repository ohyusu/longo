package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.Optional;

/**
 * Read at one locked authority revision; an empty receipt proves absence only at this cut.
 * @hidden
 */
public record CommandLookup(String scope, long revision, Optional<CommandReceipt> receipt, Optional<ControlView> control,
        ReadCut readCut, String coverage) {}
