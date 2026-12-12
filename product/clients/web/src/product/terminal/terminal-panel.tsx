import type {
  TerminalCloseResult,
  TerminalListResult,
  TerminalOpenResult,
  TerminalReadResult,
  TerminalResizeResult,
  TerminalSnapshot,
  TerminalWriteResult,
} from "@ohyusu/longo-app-client/client";
import { FitAddon } from "@xterm/addon-fit";
import { Terminal } from "@xterm/xterm";
import "@xterm/xterm/css/xterm.css";
import "./terminal-panel.css";
import { LoaderCircle, Plus, SquareTerminal, Trash2, X } from "lucide-react";
import { useCallback, useEffect, useEffectEvent, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { nextTerminalReadDelay } from "./terminal-polling";

export interface TerminalPanelActions {
  readonly listTerminals: (sessionId: string) => Promise<TerminalListResult>;
  readonly openTerminal: (sessionId: string, columns: number, rows: number) => Promise<TerminalOpenResult>;
  readonly readTerminal: (terminalId: string, cursor: number, maxCharacters: number) => Promise<TerminalReadResult>;
  readonly writeTerminal: (terminalId: string, input: string) => Promise<TerminalWriteResult>;
  readonly resizeTerminal: (terminalId: string, columns: number, rows: number) => Promise<TerminalResizeResult>;
  readonly closeTerminal: (terminalId: string) => Promise<TerminalCloseResult>;
}

const MAX_READ_CHARACTERS = 65_536;

export function TerminalPanel({
  sessionId,
  actions,
  onClose,
}: {
  readonly sessionId: string;
  readonly actions: TerminalPanelActions;
  readonly onClose: () => void;
}) {
  const i18n = useProductI18n();
  const terminalEventText = useEffectEvent(i18n.t);
  const host = useRef<HTMLDivElement>(null);
  const terminal = useRef<Terminal | null>(null);
  const fit = useRef<FitAddon | null>(null);
  const currentId = useRef("");
  const cursor = useRef(0);
  const inputQueues = useRef(new Map<string, { tail: Promise<void>; paused: boolean }>());
  const [pausedInputs, setPausedInputs] = useState<ReadonlySet<string>>(() => new Set());
  const [items, setItems] = useState<readonly TerminalSnapshot[]>([]);
  const itemsRef = useRef(items);
  const updateItems = useCallback((update: (current: readonly TerminalSnapshot[]) => readonly TerminalSnapshot[]) => {
    const next = update(itemsRef.current);
    itemsRef.current = next;
    setItems(next);
    return next;
  }, []);
  const [selectedId, setSelectedId] = useState("");
  const [loading, setLoading] = useState(true);
  const [opening, setOpening] = useState(false);
  const [failure, setFailure] = useState("");

  const selectTerminal = useCallback((terminalId: string) => {
    if (currentId.current === terminalId) return;
    currentId.current = terminalId;
    cursor.current = 0;
    setSelectedId(terminalId);
    terminal.current?.reset();
  }, []);

  useEffect(() => {
    const element = host.current;
    if (element === null) return;
    const emulator = new Terminal({
      cursorBlink: true,
      cursorStyle: "bar",
      fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
      fontSize: 12.5,
      lineHeight: 1.25,
      scrollback: 10_000,
      theme: {
        background: "#111318",
        foreground: "#d7dce5",
        cursor: "#d7dce5",
        selectionBackground: "#52627a80",
        black: "#1a1d24",
        red: "#ef7a86",
        green: "#7ec699",
        yellow: "#e5c07b",
        blue: "#78a9ff",
        magenta: "#c792ea",
        cyan: "#66c2cd",
        white: "#d7dce5",
      },
    });
    const fitter = new FitAddon();
    emulator.loadAddon(fitter);
    emulator.open(element);
    fitter.fit();
    terminal.current = emulator;
    fit.current = fitter;
    const input = emulator.onData((data) => {
      const terminalId = currentId.current;
      if (terminalId.length === 0) return;
      const queue = inputQueues.current.get(terminalId) ?? { tail: Promise.resolve(), paused: false };
      if (queue.paused) return;
      inputQueues.current.set(terminalId, queue);
      const pause = () => {
        queue.paused = true;
        setPausedInputs((ids) => new Set([...ids, terminalId]));
      };
      queue.tail = queue.tail.then(async () => {
        if (queue.paused) return;
        const result = await actions.writeTerminal(terminalId, data);
        if (!result.accepted) pause();
      }).catch(pause);
    });
    const resize = new ResizeObserver(() => {
      fitter.fit();
      const terminalId = currentId.current;
      if (terminalId.length === 0) return;
      void actions.resizeTerminal(terminalId, emulator.cols, emulator.rows).catch(() => undefined);
    });
    resize.observe(element);
    return () => {
      resize.disconnect();
      input.dispose();
      emulator.dispose();
      terminal.current = null;
      fit.current = null;
    };
  }, [actions]);

  useEffect(() => {
    let current = true;
    setLoading(true);
    setFailure("");
    void actions.listTerminals(sessionId).then((result) => {
      if (!current) return;
      updateItems(() => result.terminals);
      const preferred = result.terminals.find((item) => item.status === "RUNNING")
        ?? result.terminals.at(-1);
      if (preferred !== undefined) selectTerminal(preferred.terminalId);
    }).catch(() => {
      if (current) setFailure(terminalEventText("terminal.unavailable"));
    }).finally(() => {
      if (current) setLoading(false);
    });
    return () => {
      current = false;
      currentId.current = "";
    };
  }, [actions, selectTerminal, sessionId, updateItems]);

  useEffect(() => {
    if (selectedId.length === 0) return;
    let stopped = false;
    let timer = 0;
    const poll = async () => {
      try {
        const result = await actions.readTerminal(selectedId, cursor.current, MAX_READ_CHARACTERS);
        if (stopped || currentId.current !== selectedId) return;
        if (result.truncated) {
          terminal.current?.writeln(`\r\n${terminalEventText("terminal.outputTruncated")}\r\n`);
        }
        if (result.output.length > 0) terminal.current?.write(result.output);
        cursor.current = result.nextCursor;
        updateItems((current) => current.map((item) =>
          item.terminalId === selectedId ? result.terminal : item));
        const delay = nextTerminalReadDelay(result);
        if (delay !== undefined) timer = window.setTimeout(poll, delay);
      } catch {
        if (!stopped) {
          setFailure(terminalEventText("terminal.unavailable"));
          timer = window.setTimeout(poll, 1_000);
        }
      }
    };
    void poll();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [actions, selectedId, updateItems]);

  const openTerminal = async () => {
    const emulator = terminal.current;
    if (opening || emulator === null) return;
    setOpening(true);
    setFailure("");
    try {
      fit.current?.fit();
      const result = await actions.openTerminal(sessionId, emulator.cols, emulator.rows);
      if (terminal.current !== emulator) {
        await actions.closeTerminal(result.terminal.terminalId);
        return;
      }
      updateItems((current) => [...current, result.terminal]);
      selectTerminal(result.terminal.terminalId);
      if (result.truncated) emulator.writeln(i18n.t("terminal.outputTruncated"));
      if (result.output.length > 0) emulator.write(result.output);
      cursor.current = result.nextCursor;
      emulator.focus();
    } catch {
      setFailure(i18n.t("terminal.openFailed"));
    } finally {
      setOpening(false);
    }
  };

  const closeSelected = async () => {
    if (selectedId.length === 0) return;
    const closingId = selectedId;
    try {
      await actions.closeTerminal(closingId);
      const remaining = updateItems((current) => current.filter((item) => item.terminalId !== closingId));
      if (currentId.current === closingId) {
        selectTerminal(remaining.at(-1)?.terminalId ?? "");
      }
    } catch {
      setFailure(i18n.t("terminal.unavailable"));
    }
  };

  const selected = items.find((item) => item.terminalId === selectedId);
  return (
    <section
      id="longo-terminal-panel"
      data-terminal-panel
      aria-label={i18n.t("terminal.label")}
      className="terminal-panel"
    >
      <header className="terminal-panel__header">
        <SquareTerminal className="terminal-panel__heading-icon" aria-hidden="true" />
        <span className="terminal-panel__heading">{i18n.t("terminal.label")}</span>
        <div className="terminal-panel__tabs" role="tablist">
          {items.map((item, index) => (
            <button
              key={item.terminalId}
              type="button"
              role="tab"
              aria-selected={item.terminalId === selectedId}
              onClick={() => selectTerminal(item.terminalId)}
              className="terminal-panel__tab"
            >
              <span className="terminal-panel__status" data-running={item.status === "RUNNING"} />
              {item.title} {items.length > 1 ? index + 1 : ""}
            </button>
          ))}
        </div>
        <Button
          variant="ghost"
          size="icon"
          className="terminal-panel__button"
          aria-label={i18n.t("terminal.new")}
          onClick={() => void openTerminal()}
          disabled={opening || items.length >= 4}
        >
          {opening ? <LoaderCircle className="terminal-panel__spinner" /> : <Plus className="terminal-panel__icon" />}
        </Button>
        <Button
          variant="ghost"
          size="icon"
          className="terminal-panel__button"
          aria-label={i18n.t("terminal.closeSession")}
          onClick={() => void closeSelected()}
          disabled={selected === undefined}
        >
          <Trash2 className="terminal-panel__icon" />
        </Button>
        <Button
          variant="ghost"
          size="icon"
          className="terminal-panel__button"
          aria-label={i18n.t("terminal.hide")}
          onClick={onClose}
        >
          <X className="terminal-panel__icon" />
        </Button>
      </header>
      {pausedInputs.has(selectedId) && (
        <div role="alert" className="terminal-panel__failure">
          {i18n.t("terminal.inputPaused")}
          <Button variant="secondary" size="sm" onClick={() => {
            // Retire the old queue. Its pending callbacks stay paused forever,
            // including a queued Enter that could execute a partial command.
            inputQueues.current.delete(selectedId);
            setPausedInputs((ids) => new Set([...ids].filter((id) => id !== selectedId)));
            terminal.current?.focus();
          }}>{i18n.t("terminal.resumeInput")}</Button>
        </div>
      )}
      {failure.length > 0 && (
        <div role="status" className="terminal-panel__failure">
          {failure}
        </div>
      )}
      <div className="terminal-panel__body">
        <div ref={host} className="terminal-panel__emulator" />
        {!loading && items.length === 0 && (
          <div className="terminal-panel__empty">
            <Button variant="secondary" size="sm" onClick={() => void openTerminal()} disabled={opening}>
              {opening ? <LoaderCircle className="terminal-panel__spinner" /> : <SquareTerminal className="terminal-panel__icon" />}
              {i18n.t("terminal.open")}
            </Button>
          </div>
        )}
      </div>
    </section>
  );
}
