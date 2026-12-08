# Managed Summary: standalone HTTP example

English | [简体中文](README.zh.md)

This standalone client uses the supported Client and Session entry points. Its Host is a separate Java application using the public service author, the original PostgreSQL Session authority, CF native workers, and the final accounted model binding. Both POMs are independent of the repository parent/reactor.

The Host and verification drivers use same-version internal codecs for exact material and evidence checks. Those implementation types are not supported application APIs.

The controlled HTTP model peer verifies the actual four requests: original foreground, Summary in the same Run, successor while Summary is pending, and later adoption. It checks the exact summarized prefix and the complete unsummarized suffix. A normal Host stop/restart uses the same database, bundle, keys and original command identities; a second client JVM reads the original results without another provider call.

The Summary and foreground share original Run budgets. The read-only SQL observer correlates actual provider entry files with original attempt, usage and logical-result rows; reservations alone are not counted as provider calls. This example does not qualify online model quality, economics, production readiness or crash windows.

Use JDK 21+, Maven and Python 3.9+. Follow the [Host setup](host/README.md) to install matching product and CompileFlow artifacts into the same Maven repository. From this example directory, build the independent client and Host artifacts:

```sh
mvn -f pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
mvn -f host/pom.xml package dependency:build-classpath -Dmdep.outputFile=dependencies.txt
```

Supply explicit JAR-only classpaths consisting of each application JAR followed by its resolved dependencies. The client closure must contain neither service nor CF runtime artifacts. See the [Host setup](host/README.md) for classpath construction, the dedicated database, and the runner.
