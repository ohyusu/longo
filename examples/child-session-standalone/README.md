# Continuous child Sessions

English | [简体中文](README.zh.md)

This independent application connects a coordinator to a separately owned researcher Agent through the common Session contract. It runs the same scenarios through direct Java access and Local HTTP with the first-party client. Both Agents use the actual DeepSeek adapter against a deterministic local SSE peer; the fixture does not measure online model quality.

From the Longo repository root, install the matching artifacts and BOM with `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install`. Run the verifier from the repository root (JDK 17+, Maven, Python 3.9+):

```sh
python3 scripts/verify_child_session.py \
  --output /tmp/longo-child-session-consumption \
  --maven /path/to/mvn \
  --maven-repository /path/to/maven-repository \
  --java /path/to/jdk/bin/java
```

The output must be a new directory outside the repository. The verifier builds an independent POM, records exact runtime JAR hashes, runs both entry points, and retains original requests, receipts, public observations, output materials and cleanup results. The application compiles with release 17; qualification applies to the JDK actually used for the run.

Each entry point exercises 13 real adapter requests and two application READ tool calls:

- Parent Turn 1 launches a required child goal. The parent collects its exact source into the original tool result and a subsequent model request before finalizing.
- Parent Turn 2 follows up through the same link and child Session. Its child model request contains the original first-goal history. Reading the old delivery cannot satisfy the held second goal.
- Current parent permission withdrawal and an unregistered target both prevent child CREATE dispatch.
- A real child CREATE is accepted while its original reply is held. The original parent cannot publish success; explicit NOT_ADOPTED settlement preserves its failure and releases the next parent Turn. Releasing the old CREATE reply does not start child SUBMIT or rewrite the original parent outcome.
- Closing the parent owner leaves the borrowed child owner usable. The application closes both owners separately.

Host target bindings are explicit and immutable. Child permissions remain independent. The example selects and checks `RunLimits.defaults()` through the existing child Session configuration, with four child Session and sixteen goal lifetime slots for each parent Session. Those limits are not a shared family cost budget. Child APIs require the advertised Local child-work profile; unsupported profiles must reject before business dispatch.

PostgreSQL, Managed recovery, shared family budgets, cross-principal delegation and cross-JVM continuation are outside this example. No CF Durable runtime, Node, testkit or test classes are required. The JSON support checks are not substituted for JUnit component evidence.

This consumer exercises the described Local scenarios; it does not qualify Managed child execution or production deployment.
