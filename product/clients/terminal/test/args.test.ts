import { describe, expect, test } from "bun:test";
import {
  parseTerminalArguments,
  resolveTerminalSessionId,
  TerminalHelp,
} from "../src/args.js";

describe("parseTerminalArguments", () => {
  test("preserves an exact argv vector without shell interpretation", () => {
    const parsed = parseTerminalArguments([
      "--runtime-command", "/opt/longo/runtime",
      "--runtime-arg", "-Dpath=a b;$HOME",
      "--runtime-arg", "--literal=*",
      "--runtime-cwd", ".",
      "--prompt", "Fix the test",
      "--session-id", "opaque/session",
      "--actor", "developer:test",
    ]);
    expect(parsed.runtimeCommand).toBe("/opt/longo/runtime");
    expect(parsed.runtimeArgs).toEqual(["-Dpath=a b;$HOME", "--literal=*"]);
    expect(parsed.prompt).toBe("Fix the test");
    expect(parsed.sessionId).toBe("opaque/session");
    expect(parsed.continueSession).toBeFalse();
    expect(parsed.resumeSession).toBeFalse();
    expect(parsed.actor).toBe("developer:test");
    expect(parsed.web).toBeFalse();
    expect(parsed.noOpen).toBeFalse();
  });

  test("routes the Web surface without accepting unsupported session state", () => {
    const parsed = parseTerminalArguments([
      "--runtime-command", "/runtime/web", "--web", "--no-open",
    ]);
    expect(parsed.web).toBeTrue();
    expect(parsed.noOpen).toBeTrue();
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime/web", "--no-open",
    ])).toThrow("requires --web");
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime/web", "--web", "--resume",
    ])).toThrow("Workbench composer and Session rail");
  });

  test("parses exclusive project session navigation flags", () => {
    const continued = parseTerminalArguments([
      "--runtime-command", "/runtime", "--continue", "--prompt", "Continue",
    ]);
    expect(continued.continueSession).toBeTrue();
    expect(continued.resumeSession).toBeFalse();

    const resumed = parseTerminalArguments([
      "--runtime-command", "/runtime", "--resume",
    ]);
    expect(resumed.resumeSession).toBeTrue();
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime", "--resume", "--continue",
    ])).toThrow("Use only one");
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime", "--resume", "--prompt", "Not yet",
    ])).toThrow("interactive picker");
  });

  test("rejects unknown flags and missing values", () => {
    expect(() => parseTerminalArguments(["--unknown"])).toThrow("Unknown terminal argument");
    expect(() => parseTerminalArguments(["--runtime-command"])).toThrow("requires a non-empty value");
  });

  test("rejects session identities that would make the resume command unsafe", () => {
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime", "--session-id", "session;touch-pwned",
    ])).toThrow("portable characters");
    expect(() => parseTerminalArguments([
      "--runtime-command", "/runtime", "--session-id", `s${"a".repeat(160)}`,
    ])).toThrow("1-160");
  });

  test("signals help without trying to resolve a bundled Runtime", () => {
    expect(() => parseTerminalArguments(["--help"])).toThrow(TerminalHelp);
  });

  test("creates a bounded persistent identity only when none was supplied", () => {
    expect(resolveTerminalSessionId("existing/session")).toBe("existing/session");
    expect(resolveTerminalSessionId("")).toMatch(
      /^session_[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/,
    );
  });
});
