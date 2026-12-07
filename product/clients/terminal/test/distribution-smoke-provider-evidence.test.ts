import { expect, test } from "bun:test";
import { assertToolRoundTrip } from "../src/distribution-smoke-provider-evidence.js";
import { PRIVATE_TOOL_REASONING } from "../src/distribution-smoke-scenario.js";

const result = JSON.stringify({
  coverage: "COMPLETE",
  ignore: {
    policy: "WORKSPACE_GITIGNORE_ONLY", coverage: "COMPLETE",
    filesLoaded: 1, rulesLoaded: 1, disabledForExplicitRoot: false,
  },
  entries: [{ path: "README.md" }],
});
const facts = '[CompileFlow tool result facts v1]\n'
  + '{"toolName":"list_files","outcome":"SUCCEEDED","admission":"ACCEPTED",'
  + '"disposition":"CONTINUE","errorCode":"","admissionCode":""}\n'
  + '[Tool-owned output follows]\n';

function roundTrip(content: string): void {
  assertToolRoundTrip({ messages: [
    { role: "assistant", tool_calls: [{ id: "call_product_inventory" }], reasoning_content: PRIVATE_TOOL_REASONING },
    { role: "tool", tool_call_id: "call_product_inventory", content },
  ] });
}

test("reads the inventory payload after the accepted runtime facts", () => {
  expect(() => roundTrip(facts + result)).not.toThrow();
});

test("requires the exact runtime facts and the complete inventory", () => {
  expect(() => roundTrip(result)).toThrow();
  expect(() => roundTrip(facts.replace("ACCEPTED", "REJECTED") + result)).toThrow();
  expect(() => roundTrip(facts + result.replace("README.md", "other.md"))).toThrow();
});
