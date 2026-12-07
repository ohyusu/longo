# Standalone Durable model progress consumer

English | [简体中文](README.zh.md)

This standalone Maven project depends only on the public `longo-durable` artifact. It uses a network-free, credential-free model to demonstrate how existing `ModelStreamEvent` events reach a bounded asynchronous consumer while preserving the original Run/Turn/Effect and leaving the final Provider response unchanged.

This is a runnable consumption check at the adapter boundary. A normal application calls `binding.withProgress(delivery)` once; `DurableAgentHost` automatically owns opening and closing the scope. To operate without a database/CF worker, this example opens the scope manually at the public adapter boundary. It is not a substitute for durable execution, recovery or production database acceptance.

Install the matching Longo and CF artifacts in the local Maven repository first. Then run from this directory (JDK 17):

```sh
mvn -o -B -ntp package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp "target/classes:$(cat target/classpath.txt)" example.DurableProgressMain
```

Success prints `PASS: public artifact progress, original identities, final response and owned lifecycle`. The classpath should contain only this example's target/classes and dependency JARs; do not append Longo reactor target/classes to mask stale artifacts.

The application creates one delivery and can share it across multiple bindings. Close the Host before the delivery. Transient previews may be truncated or lost; discard previews that arrive after displaying a committed result. After restart, read only already committed facts. See [Durable transient model progress (Chinese)](../../integrations/compileflow/longo-durable/TRANSIENT_MODEL_PROGRESS.md) for further boundaries.
