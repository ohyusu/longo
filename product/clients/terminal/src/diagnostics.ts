const MAX_DIAGNOSTIC_CHARACTERS = 8_192;

/** Bounded stderr/client diagnostic tail; protocol stdout is never captured. */
export class TerminalDiagnostics {
  private tail = "";

  append(value: string): void {
    this.tail = `${this.tail}${value}`.slice(-MAX_DIAGNOSTIC_CHARACTERS);
  }

  renderFailure(cause: unknown, debug: boolean): string {
    const message = cause instanceof Error ? cause.message : String(cause);
    let rendered = `longo: ${sanitize(message)}\n`;
    if (this.tail.length === 0) return rendered;
    if (!debug) {
      return `${rendered}longo: Runtime diagnostics were captured; set LONGO_TERMINAL_DEBUG=1 to print the bounded tail\n`;
    }
    rendered += "longo: bounded Runtime diagnostic tail follows (protocol stdout is excluded)\n";
    return `${rendered}${sanitize(this.tail).trimEnd()}\n`;
  }
}

function sanitize(value: string): string {
  return value.replace(/\r\n/gu, "\n")
    .replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu,
      (character) => character === "\n" || character === "\t" ? character : "�");
}
