import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";
import * as ts from "typescript";

const url = new URL("../scripts/smoke-packaged-app.ts", import.meta.url);
const source = ts.createSourceFile(url.pathname, readFileSync(url, "utf8"), ts.ScriptTarget.Latest, true);
const smokeTry = source.statements.find(ts.isTryStatement);
assert.ok(smokeTry);
const checks = smokeTry.tryBlock.statements.filter((node) => {
  if (ts.isVariableStatement(node)) return node.declarationList.declarations.some((item) =>
    ["expectedInterruptedProviderRequests", "expectedTitlesAtRecoveryDispatch"].includes(item.name.getText(source)));
  return ts.isIfStatement(node) && /^(?:interruptedProviderRequests|titleRequestsAtRecoveryDispatch)\s*!==/u
    .test(node.expression.getText(source));
});
assert.ok(checks.length >= 2, "Exercise the actual packaged Provider count checks");
const entry = ts.transpile(checks.map((node) => node.getText(source)).join("\n"), { target: ts.ScriptTarget.ES2022 });

function requireCounts(nativeWindows: boolean, interruptedProviderRequests: number,
  interruptedTitleProviderRequests: number, titleRequestsAtRecoveryDispatch: number | undefined): void {
  runInNewContext(entry, { nativeWindows, interruptedProviderRequests,
    interruptedTitleProviderRequests, titleRequestsAtRecoveryDispatch });
}

test("Windows packaged evidence rejects a third Provider call or title work during refused recovery", () => {
  assert.doesNotThrow(() => requireCounts(true, 2, 1, undefined));
  assert.throws(() => requireCounts(true, 3, 1, 1));
  assert.throws(() => requireCounts(true, 2, 2, undefined));
  assert.throws(() => requireCounts(true, 2, 1, 1));
});

test("supported native platforms still require the third Provider call after explicit recovery", () => {
  assert.doesNotThrow(() => requireCounts(false, 3, 1, 1));
  assert.throws(() => requireCounts(false, 2, 1, undefined));
  assert.throws(() => requireCounts(false, 3, 1, undefined));
});
