import assert from "node:assert/strict";
import * as root from "@ohyusu/longo-app-client";
import * as approval from "@ohyusu/longo-app-client/approval-evidence";
import * as inspection from "@ohyusu/longo-app-client/approval-inspection";
import * as artifacts from "@ohyusu/longo-app-client/artifact-viewer";
import * as client from "@ohyusu/longo-app-client/client";
import * as delivery from "@ohyusu/longo-app-client/delivery-evidence";
import * as platform from "@ohyusu/longo-app-client/platform";
import * as projection from "@ohyusu/longo-app-client/projection";
import * as prompt from "@ohyusu/longo-app-client/prompt";

for (const entry of [root, approval, inspection, artifacts, client, delivery,
  platform, projection, prompt]) assert.ok(Object.keys(entry).length > 0);
assert.equal(root.LongoAppClient, client.LongoAppClient);
assert.equal(root.LongoSessionClient, client.LongoSessionClient);
assert.equal(root.AppProtocolViolation, client.AppProtocolViolation);
assert.ok(new root.AppProtocolViolation("package-identity") instanceof client.AppProtocolViolation);
assert.equal(root.createEmptyPromptDraft, prompt.createEmptyPromptDraft);
console.log(JSON.stringify({ packageNameImports: 9, sharedIdentity: true, serviceStarted: false }));
