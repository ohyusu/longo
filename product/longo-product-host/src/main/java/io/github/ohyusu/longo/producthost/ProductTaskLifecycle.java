package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.task.CodeTask;
import java.util.concurrent.CompletionStage;

/**
 * Trusted Product Host lifecycle after the execution authority has drained.
 */
public interface ProductTaskLifecycle extends CodeTask {
    CompletionStage<Void> suspendRetainedExecution();
}
