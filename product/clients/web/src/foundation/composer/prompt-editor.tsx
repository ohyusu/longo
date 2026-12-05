import type {
  PromptDraft,
  PromptReference,
} from "@ohyusu/longo-app-client/prompt";
import { LexicalComposer } from "@lexical/react/LexicalComposer";
import { ContentEditable } from "@lexical/react/LexicalContentEditable";
import { LexicalErrorBoundary } from "@lexical/react/LexicalErrorBoundary";
import { HistoryPlugin } from "@lexical/react/LexicalHistoryPlugin";
import { OnChangePlugin } from "@lexical/react/LexicalOnChangePlugin";
import { PlainTextPlugin } from "@lexical/react/LexicalPlainTextPlugin";
import { useLexicalComposerContext } from "@lexical/react/LexicalComposerContext";
import {
  $createParagraphNode,
  $createTextNode,
  $getRoot,
  $getSelection,
  $isElementNode,
  $isLineBreakNode,
  $isRangeSelection,
  $isTextNode,
  COMMAND_PRIORITY_HIGH,
  KEY_ARROW_DOWN_COMMAND,
  KEY_ARROW_UP_COMMAND,
  KEY_ENTER_COMMAND,
  PASTE_COMMAND,
  type EditorState,
  type LexicalEditor,
  type LexicalNode,
} from "lexical";
import {
  forwardRef,
  useEffect,
  useLayoutEffect,
  useImperativeHandle,
  useMemo,
  useRef,
} from "react";
import {
  $createReferenceNode,
  $isReferenceNode,
  ReferenceNode,
} from "./reference-node";
import {
  PromptReferenceTypeaheadPlugin,
  type PromptReferenceTypeaheadConfig,
} from "./prompt-reference-typeahead";

const LARGE_PASTE_CHARACTERS = 16_384;
const COMPOSITION_END_GRACE_MS = 100;

export interface PromptEditorHandle {
  readonly focus: () => void;
  readonly clear: () => void;
  readonly insertReference: (reference: PromptReference) => void;
}

export const PromptEditor = forwardRef<PromptEditorHandle, {
  readonly initialDraft: PromptDraft;
  readonly focusRequest?: number;
  readonly disabled?: boolean;
  readonly ariaLabel: string;
  readonly placeholder: string;
  readonly onDraftChange: (draft: PromptDraft) => void;
  readonly onSubmitRequest: () => void;
  readonly onAlternateSubmitRequest?: () => void;
  readonly onLargePaste: (text: string) => void;
  readonly history?: readonly string[];
  readonly referenceTypeahead?: PromptReferenceTypeaheadConfig;
}>(function PromptEditor({
  initialDraft,
  focusRequest = 0,
  disabled = false,
  ariaLabel,
  placeholder,
  onDraftChange,
  onSubmitRequest,
  onAlternateSubmitRequest,
  onLargePaste,
  history = [],
  referenceTypeahead,
}, ref) {
  const initialConfig = useMemo(() => ({
    namespace: "LongoPromptEditor",
    editable: !disabled,
    nodes: [ReferenceNode],
    theme: {
      paragraph: "m-0 min-h-6",
    },
    editorState: () => writeDraft(initialDraft),
    onError(error: Error) {
      throw error;
    },
  }), []);

  return (
    <LexicalComposer initialConfig={initialConfig}>
      <EditorBridge ref={ref} disabled={disabled} focusRequest={focusRequest} />
      <PlainTextPlugin
        contentEditable={(
          <ContentEditable
            data-composer-input="true"
            className="max-h-[var(--composer-max-height)] min-h-[5.5rem] overflow-y-auto px-4 py-3.5 text-[0.96875rem] leading-[1.65] outline-none"
            role="textbox"
            aria-label={ariaLabel}
            aria-multiline="true"
          />
        )}
        placeholder={(
          <div className="pointer-events-none absolute left-4 top-3.5 text-[0.96875rem] leading-6 text-[var(--muted-foreground)]">
            {placeholder}
          </div>
        )}
        ErrorBoundary={LexicalErrorBoundary}
      />
      <HistoryPlugin />
      <OnChangePlugin onChange={(state) => onDraftChange(readDraft(state, initialDraft))} />
      <PromptHistoryPlugin entries={history} />
      <PromptKeyboardPlugin
        onSubmitRequest={onSubmitRequest}
        {...(onAlternateSubmitRequest === undefined
          ? {}
          : { onAlternateSubmitRequest })}
        onLargePaste={onLargePaste}
      />
      {referenceTypeahead !== undefined ? (
        <PromptReferenceTypeaheadPlugin config={referenceTypeahead} />
      ) : null}
    </LexicalComposer>
  );
});

const HISTORY_NAVIGATION_TAG = "compileflow-prompt-history";

function PromptHistoryPlugin({ entries }: { readonly entries: readonly string[] }) {
  const [editor] = useLexicalComposerContext();
  const entryIndex = useRef(-1);
  const draftBeforeHistory = useRef<EditorState | null>(null);
  const entriesRef = useRef(entries);
  entriesRef.current = entries;

  useEffect(() => {
    entryIndex.current = -1;
    draftBeforeHistory.current = null;
  }, [entries]);

  useEffect(() => editor.registerUpdateListener(({ tags }) => {
    if (tags.has(HISTORY_NAVIGATION_TAG)) return;
    entryIndex.current = -1;
    draftBeforeHistory.current = null;
  }), [editor]);

  useEffect(() => {
    const navigate = (direction: "older" | "newer") => {
      const history = entriesRef.current;
      if (history.length === 0) return false;
      if (entryIndex.current < 0) {
        if (direction === "newer" || !domSelectionAtStart(editor)) return false;
        draftBeforeHistory.current = editor.getEditorState();
      }
      const next = direction === "older"
        ? Math.min(history.length - 1, entryIndex.current + 1)
        : entryIndex.current - 1;
      if (next === entryIndex.current) return true;
      entryIndex.current = next;
      if (next < 0) {
        const saved = draftBeforeHistory.current;
        draftBeforeHistory.current = null;
        if (saved !== null) editor.setEditorState(saved, { tag: HISTORY_NAVIGATION_TAG });
        return true;
      }
      editor.update(() => {
        const root = $getRoot();
        root.clear();
        const paragraph = $createParagraphNode();
        paragraph.append($createTextNode(history[next] ?? ""));
        root.append(paragraph);
        paragraph.selectEnd();
      }, { tag: HISTORY_NAVIGATION_TAG });
      return true;
    };
    const unregisterUp = editor.registerCommand(
      KEY_ARROW_UP_COMMAND,
      (event) => {
        const handled = navigate("older");
        if (handled) event?.preventDefault();
        return handled;
      },
      COMMAND_PRIORITY_HIGH,
    );
    const unregisterDown = editor.registerCommand(
      KEY_ARROW_DOWN_COMMAND,
      (event) => {
        const handled = navigate("newer");
        if (handled) event?.preventDefault();
        return handled;
      },
      COMMAND_PRIORITY_HIGH,
    );
    return () => {
      unregisterDown();
      unregisterUp();
    };
  }, [editor]);
  return null;
}

function domSelectionAtStart(editor: LexicalEditor): boolean {
  const root = editor.getRootElement();
  if (root === null) return false;
  const selection = root.ownerDocument.getSelection();
  if (selection === null || !selection.isCollapsed || selection.rangeCount === 0
    || selection.anchorNode === null || !root.contains(selection.anchorNode)) return false;
  if (selection.anchorOffset !== 0) return false;
  let node: Node | null = selection.anchorNode;
  while (node !== null && node !== root) {
    let previous = node.previousSibling;
    while (previous !== null) {
      if ((previous.textContent ?? "").length > 0) return false;
      previous = previous.previousSibling;
    }
    node = node.parentNode;
  }
  return node === root;
}

const EditorBridge = forwardRef<PromptEditorHandle, {
  readonly disabled: boolean;
  readonly focusRequest: number;
}>(
  function EditorBridge({ disabled, focusRequest }, ref) {
    const [editor] = useLexicalComposerContext();
    const fulfilledFocusRequest = useRef(0);
    useEffect(() => editor.setEditable(!disabled), [disabled, editor]);
    useEffect(() => {
      if (focusRequest <= 0 || focusRequest === fulfilledFocusRequest.current) return;
      fulfilledFocusRequest.current = focusRequest;
      editor.focus();
    }, [editor, focusRequest]);
    useImperativeHandle(ref, () => ({
      focus: () => editor.focus(),
      clear: () => editor.update(() => {
        const root = $getRoot();
        root.clear();
        root.append($createParagraphNode());
      }),
      insertReference: (reference) => editor.update(() => {
        const nodes = [$createReferenceNode(reference), $createTextNode(" ")];
        const selection = $getSelection();
        if ($isRangeSelection(selection)) {
          selection.insertNodes(nodes);
          return;
        }
        const root = $getRoot();
        const last = root.getLastChild();
        if ($isElementNode(last)) {
          last.append(...nodes);
          last.selectEnd();
          return;
        }
        const paragraph = $createParagraphNode();
        paragraph.append(...nodes);
        root.append(paragraph);
        paragraph.selectEnd();
      }),
    }), [editor]);
    return null;
  },
);

function PromptKeyboardPlugin({
  onSubmitRequest,
  onAlternateSubmitRequest,
  onLargePaste,
}: {
  readonly onSubmitRequest: () => void;
  readonly onAlternateSubmitRequest?: () => void;
  readonly onLargePaste: (text: string) => void;
}) {
  const [editor] = useLexicalComposerContext();
  const composing = useRef(false);
  const compositionEndedAt = useRef(Number.NEGATIVE_INFINITY);
  useEffect(() => {
    const start = () => {
      composing.current = true;
    };
    const end = () => {
      composing.current = false;
      compositionEndedAt.current = Date.now();
    };
    let activeRoot: HTMLElement | null = null;
    const unregister = editor.registerRootListener((root, previousRoot) => {
      previousRoot?.removeEventListener("compositionstart", start);
      previousRoot?.removeEventListener("compositionend", end);
      root?.addEventListener("compositionstart", start);
      root?.addEventListener("compositionend", end);
      activeRoot = root;
    });
    return () => {
      unregister();
      activeRoot?.removeEventListener("compositionstart", start);
      activeRoot?.removeEventListener("compositionend", end);
    };
  }, [editor]);
  useLayoutEffect(() => editor.registerCommand(
    KEY_ENTER_COMMAND,
    (event) => {
      if (event === null || event.shiftKey) return false;
      const compositionConfirming = event.isComposing
        || event.keyCode === 229
        || composing.current
        || Date.now() - compositionEndedAt.current < COMPOSITION_END_GRACE_MS;
      if (compositionConfirming) return false;
      event.preventDefault();
      if ((event.altKey || event.metaKey || event.ctrlKey)
        && onAlternateSubmitRequest !== undefined) {
        onAlternateSubmitRequest();
      } else {
        onSubmitRequest();
      }
      return true;
    },
    COMMAND_PRIORITY_HIGH,
  ), [editor, onAlternateSubmitRequest, onSubmitRequest]);
  useEffect(() => editor.registerCommand(
    PASTE_COMMAND,
    (event) => {
      if (typeof ClipboardEvent === "undefined"
        || !(event instanceof ClipboardEvent)) return false;
      const text = event.clipboardData?.getData("text/plain") ?? "";
      if (text.length < LARGE_PASTE_CHARACTERS) return false;
      event.preventDefault();
      onLargePaste(text);
      return true;
    },
    COMMAND_PRIORITY_HIGH,
  ), [editor, onLargePaste]);
  return null;
}

function writeDraft(draft: PromptDraft): void {
  const root = $getRoot();
  root.clear();
  const paragraph = $createParagraphNode();
  for (const part of draft.parts) {
    paragraph.append(part.type === "text"
      ? $createTextNode(part.text)
      : $createReferenceNode(part.reference));
  }
  root.append(paragraph);
}

function readDraft(state: EditorState, base: PromptDraft): PromptDraft {
  return state.read(() => {
    const parts: PromptDraft["parts"][number][] = [];
    const children = $getRoot().getChildren();
    children.forEach((child, index) => {
      appendNode(child, parts);
      if (index < children.length - 1) parts.push({ type: "text", text: "\n" });
    });
    return Object.freeze({
      version: 1 as const,
      parts: Object.freeze(parts),
      attachments: base.attachments,
      metadata: base.metadata,
    });
  });
}

function appendNode(node: LexicalNode, parts: PromptDraft["parts"][number][]): void {
  if ($isTextNode(node)) {
    parts.push({ type: "text", text: node.getTextContent() });
    return;
  }
  if ($isReferenceNode(node)) {
    parts.push({ type: "reference", reference: node.getReference() });
    return;
  }
  if ($isLineBreakNode(node)) {
    parts.push({ type: "text", text: "\n" });
    return;
  }
  if ($isElementNode(node)) {
    for (const child of node.getChildren()) appendNode(child, parts);
  }
}
