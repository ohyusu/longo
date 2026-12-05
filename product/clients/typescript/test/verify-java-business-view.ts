import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { sessionObject, sessionText, validateSessionResult } from "../src/session-protocol-validation.js";

// Run with Bun: test/verify-java-business-view.ts <public-view.json> <prepared-view-request.json>.
// The request must come from the original Java Interaction/material read, independently of this view.
const [materialPath, requestPath] = process.argv.slice(2);
assert.ok(materialPath && requestPath && process.argv.length === 4, "Expected material and original request paths");
const bytes = readFileSync(materialPath);
const declaration = sessionObject(JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes)));
const request = sessionObject(JSON.parse(readFileSync(requestPath, "utf8")));
assert.deepEqual(Object.keys(request).sort(), [
  "scope", "sessionId", "turnId", "interactionId", "expectedRevision", "preparedCallRef", "preparedCallViewRef",
].sort());
assert.equal(declaration.schema, "cfa.prepared-business-view/1");
assert.equal(declaration.kind, "BUSINESS_QUERYABLE_WRITE");
const viewDigest = "sha256:" + createHash("sha256").update(bytes).digest("hex");
assert.equal(viewDigest, request.preparedCallViewRef, "Original Java public material bytes must match their reference");
assert.notEqual(request.preparedCallRef, request.preparedCallViewRef, "Approval must keep the private prepared reference");
const response = { declaration };
assert.equal(validateSessionResult("interaction/preparedView", request, response), response);

let rejectedCounterexamples = 0;
function rejected(changedRequest: unknown, changedDeclaration: unknown = declaration): void {
  assert.throws(() => validateSessionResult("interaction/preparedView", changedRequest, { declaration: changedDeclaration }));
  rejectedCounterexamples += 1;
}
for (const field of ["scope", "sessionId", "turnId", "interactionId"] as const) {
  const original = sessionText(request[field]);
  rejected({ ...request, [field]: original === "different-target" ? "another-target" : "different-target" });
}
rejected({ ...request, expectedRevision: request.expectedRevision === "1" ? "2" : "1" });
rejected({ ...request, preparedCallRef: request.preparedCallViewRef });
rejected(request, { ...declaration, finalInput: sessionText(declaration.finalInput) + " " });
rejected(request, { ...declaration, businessKey: sessionText(declaration.businessKey) + " " });
const target = sessionObject(declaration.target);
rejected(request, { ...declaration, target: { ...target, accountId: target.accountId === "different-account" ? "another-account" : "different-account" } });

process.stdout.write(JSON.stringify({
  status: "PASS",
  scope: "Actual Java public material bytes through the TypeScript Session strict reader; no provider or resource mutation",
  materialPath: resolve(materialPath),
  requestPath: resolve(requestPath),
  byteLength: bytes.length,
  publicViewDigest: viewDigest,
  originalPreparedCallRef: request.preparedCallRef,
  finalInputSha256: createHash("sha256").update(sessionText(declaration.finalInput), "utf8").digest("hex"),
  exactBusinessKeySha256: createHash("sha256").update(sessionText(declaration.businessKey), "utf8").digest("hex"),
  rejectedCounterexamples,
}) + "\n");
