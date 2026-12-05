package io.github.ohyusu.longo.mcp;

/** Internal bounded failure; never retains remote payloads, launch credentials or exception messages. */
final class McpFailure extends RuntimeException {
    final String code;
    final boolean dispatched;
    McpFailure(String code, boolean dispatched) {
        super(code); this.code = code; this.dispatched = dispatched;
    }
}
