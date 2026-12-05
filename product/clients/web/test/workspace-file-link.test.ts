import { describe, expect, test } from "vitest";
import { parseWorkspaceFileLink } from "@/foundation/markdown/workspace-file-link";

describe("explicit workspace file link intents", () => {
  test.each([
    ["README.md", "README.md", 1],
    ["./src/Foo.java:42:7", "./src/Foo.java", 42],
    ["/workspace/src/Foo.java#L42C7-L48C8", "/workspace/src/Foo.java", 42],
    ["src/Foo.java:42-48", "src/Foo.java", 42],
    ["C:\\repo\\Foo.java:42", "C:\\repo\\Foo.java", 42],
    ["src/space%20name.java#L2", "src/space name.java", 2],
    ["src/percent%2520.java", "src/percent%20.java", 1],
    ["src/hash%23name.java:2", "src/hash#name.java", 2],
  ])("parses %s without deriving workspace authority", (href, path, startLine) => {
    expect(parseWorkspaceFileLink(href as string)).toEqual({ path, startLine });
  });
  test.each([
    "javascript:42", "data:text/plain,x", "file:///tmp/key", "https://example.com/a", "https://user:pass@example.com",
    "//server/share", "\\\\server\\share", "%2f%2fserver/share", "../secret", "src/%2e%2e/secret", "~/key",
    "src/file#section", "src/file?download=1", "#L42", "src/%ZZ", "src/%00key", "src/line\nkey", "src/a:0", "src/a:2147483648",
  ])("rejects unsupported or hostile destination %s", (href) => {
    expect(parseWorkspaceFileLink(href)).toBeNull();
  });
});
