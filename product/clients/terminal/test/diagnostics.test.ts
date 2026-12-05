import { describe, expect, test } from "bun:test";
import { TerminalDiagnostics } from "../src/diagnostics.js";

describe("TerminalDiagnostics", () => {
  test("keeps Runtime stderr private by default", () => {
    const diagnostics = new TerminalDiagnostics();
    diagnostics.append("secret diagnostic\n");
    const rendered = diagnostics.renderFailure(new Error("transport failed"), false);
    expect(rendered).toContain("transport failed");
    expect(rendered).toContain("LONGO_TERMINAL_DEBUG=1");
    expect(rendered).not.toContain("secret diagnostic");
  });

  test("neutralizes Unicode and carriage-return controls without losing log lines", () => {
    const diagnostics = new TerminalDiagnostics();
    diagnostics.append("first\r\n\tsecond\u009b31m\u202ehidden\roverwrite\u2028tail");
    for (const debug of [false, true]) {
      const rendered = diagnostics.renderFailure(new Error("failed\u0085\u2066message\rrewrite"), debug);
      expect(rendered.replaceAll("\n", "").replaceAll("\t", ""))
        .not.toMatch(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u);
      expect(rendered).toContain("failed��message�rewrite");
      if (debug) expect(rendered).toContain("first\n\tsecond�31m�hidden�overwrite�tail");
      else expect(rendered).not.toContain("hidden");
    }
  });

  test("prints only a bounded sanitized tail under explicit debug opt-in", () => {
    const diagnostics = new TerminalDiagnostics();
    diagnostics.append(`${"x".repeat(9_000)}\u0001tail`);
    const rendered = diagnostics.renderFailure("failed", true);
    expect(rendered).not.toContain("\u0001");
    expect(rendered).toEndWith("�tail\n");
    expect(rendered.length).toBeLessThan(8_500);
  });
});
