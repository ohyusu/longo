import type { AppServerProcessOptions, TransportExit } from "@ohyusu/longo-app-client";
import * as root from "@ohyusu/longo-app-client";
import * as approval from "@ohyusu/longo-app-client/approval-evidence";
import * as inspection from "@ohyusu/longo-app-client/approval-inspection";
import * as artifacts from "@ohyusu/longo-app-client/artifact-viewer";
import * as client from "@ohyusu/longo-app-client/client";
import * as delivery from "@ohyusu/longo-app-client/delivery-evidence";
import * as platform from "@ohyusu/longo-app-client/platform";
import * as projection from "@ohyusu/longo-app-client/projection";
import * as prompt from "@ohyusu/longo-app-client/prompt";

const options: AppServerProcessOptions = { command: "java", args: ["-version"] };
const exit: TransportExit = { code: null, signal: "SIGTERM" };
// Preserve the existing Node signal contract; arbitrary strings are not signals.
// @ts-expect-error an unrecognized signal must remain a type error
const invalidExit: TransportExit = { code: null, signal: "NOT_A_SIGNAL" };
void [options, exit, invalidExit, root, approval, inspection, artifacts, client,
  delivery, platform, projection, prompt];
