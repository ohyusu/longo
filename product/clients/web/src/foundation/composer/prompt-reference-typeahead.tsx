import type { PromptReference } from "@ohyusu/longo-app-client/prompt";
import {
  LexicalTypeaheadMenuPlugin,
  MenuOption,
  useBasicTypeaheadTriggerMatch,
} from "@lexical/react/LexicalTypeaheadMenuPlugin";
import { useLexicalComposerContext } from "@lexical/react/LexicalComposerContext";
import { File, Folder, LoaderCircle, Sparkles } from "lucide-react";
import { useEffect, useId, useRef, useState, type ReactNode, type ReactPortal } from "react";
import { createPortal } from "react-dom";
import { $createTextNode, COMMAND_PRIORITY_CRITICAL, KEY_ENTER_COMMAND } from "lexical";
import { $createReferenceNode } from "./reference-node";

export type PromptReferenceTypeaheadKind = "workspace" | "skill";

export interface PromptReferenceTypeaheadConfig {
  readonly search: (
    query: string,
    kind: PromptReferenceTypeaheadKind,
  ) => Promise<readonly PromptReference[]>;
  readonly copy: {
    readonly workspaceTitle: string;
    readonly skillTitle: string;
    readonly searching: string;
    readonly prompt: string;
    readonly noResults: string;
    readonly failed: string;
    readonly keyboardHint: string;
  };
}

class ReferenceOption extends MenuOption {
  readonly reference: PromptReference;

  constructor(reference: PromptReference) {
    super(reference.id);
    this.reference = reference;
  }
}

/**
 * Cursor-anchored quick lookup for Java-issued references. Lexical owns only
 * input mechanics; the selected value remains an editor-independent
 * {@link PromptReference} and is rebound by Java again on submission.
 */
export function PromptReferenceTypeaheadPlugin({
  config,
}: {
  readonly config: PromptReferenceTypeaheadConfig;
}) {
  return (
    <>
      <ReferenceTypeahead trigger="@" kind="workspace" config={config} />
      <ReferenceTypeahead trigger="$" kind="skill" config={config} />
    </>
  );
}

function ReferenceTypeahead({
  trigger,
  kind,
  config,
}: {
  readonly trigger: "@" | "$";
  readonly kind: PromptReferenceTypeaheadKind;
  readonly config: PromptReferenceTypeaheadConfig;
}) {
  const [editor] = useLexicalComposerContext();
  const anchorBaseClassName = `longo-reference-typeahead-${kind}`;
  const anchorInstanceClassName = `${anchorBaseClassName}-${useId().replace(/[^a-zA-Z0-9_-]/gu, "")}`;
  const anchorClassName = `${anchorBaseClassName} ${anchorInstanceClassName}`;
  const [menuHost, setMenuHost] = useState<HTMLDivElement | null>(null);
  const [query, setQuery] = useState<string | null>(null);
  const [status, setStatus] = useState<"idle" | "loading" | "ready" | "failed">("idle");
  const [matches, setMatches] = useState<{
    readonly query: string;
    readonly config: PromptReferenceTypeaheadConfig;
    readonly options: ReferenceOption[];
  }>();
  const options = matches?.query === query && matches?.config === config ? matches.options : [];
  // Keep Enter owned by the lookup while its answer is pending. Otherwise
  // Lexical can fall through to the submit handler when options are empty.
  useEffect(() => editor.registerCommand(KEY_ENTER_COMMAND, (event) => {
    if (query === null || query.length === 0 || options.length > 0 || event?.isComposing
      || editor.isComposing() || status === "failed" || (status === "ready" && matches?.query === query)) return false;
    event?.preventDefault();
    return true;
  }, COMMAND_PRIORITY_CRITICAL), [editor, matches, options.length, query, status]);
  const generation = useRef(0);
  const triggerFn = useBasicTypeaheadTriggerMatch(trigger, {
    minLength: 0,
    maxLength: 128,
  });
  const title = kind === "workspace"
    ? config.copy.workspaceTitle
    : config.copy.skillTitle;

  useEffect(() => {
    const ownerDocument = editor.getRootElement()?.ownerDocument ?? document;
    const host = ownerDocument.createElement("div");
    host.hidden = true;
    host.setAttribute("aria-hidden", "true");
    host.dataset.referenceTypeaheadHost = kind;
    ownerDocument.body.append(host);
    setMenuHost(host);
    return () => {
      host.remove();
    };
  }, [editor, kind]);

  useEffect(() => {
    if (menuHost === null) return;
    const syncAnchorAccessibility = () => {
      const closed = query === null;
      menuHost.hidden = closed;
      menuHost.setAttribute("aria-hidden", closed ? "true" : "false");
      menuHost.querySelectorAll(`.${anchorInstanceClassName}`).forEach((anchor) => {
        if (anchor.getAttribute("aria-label") !== title) anchor.setAttribute("aria-label", title);
        const hidden = closed || anchor.childElementCount === 0 ? "true" : "false";
        if (anchor.getAttribute("aria-hidden") !== hidden) anchor.setAttribute("aria-hidden", hidden);
      });
    };
    syncAnchorAccessibility();
    // Lexical owns the anchor element imperatively. Keeping it below a
    // React-owned host prevents closed menus from leaking into document.body
    // and makes editor unmount remove the entire transient surface.
    const observer = new MutationObserver(syncAnchorAccessibility);
    observer.observe(menuHost, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["class", "aria-label"],
    });
    return () => observer.disconnect();
  }, [anchorInstanceClassName, menuHost, query, title]);

  useEffect(() => {
    const current = ++generation.current;
    if (query === null || query.trim().length === 0) {
      setStatus("idle");
      setMatches(undefined);
      return;
    }
    setStatus("loading");
    const timer = window.setTimeout(() => {
      void config.search(query, kind).then((references) => {
        if (current !== generation.current) return;
        const accepted = references.filter((reference) => kind === "skill"
          ? reference.type === "skill"
          : reference.type === "file" || reference.type === "directory");
        setMatches({ query, config, options: accepted.slice(0, 8).map((reference) => new ReferenceOption(reference)) });
        setStatus("ready");
      }).catch(() => {
        if (current !== generation.current) return;
        setMatches(undefined);
        setStatus("failed");
      });
    }, 120);
    return () => window.clearTimeout(timer);
  }, [config, kind, query]);

  const menuStatus = status === "idle"
    ? config.copy.prompt
    : status === "loading"
    ? config.copy.searching
    : status === "failed"
      ? config.copy.failed
      : config.copy.noResults;

  if (menuHost === null) return null;

  return (
    <LexicalTypeaheadMenuPlugin<ReferenceOption>
      anchorClassName={anchorClassName}
      parent={menuHost}
      commandPriority={COMMAND_PRIORITY_CRITICAL}
      triggerFn={triggerFn}
      onQueryChange={setQuery}
      options={options}
      onSelectOption={(option, node, closeMenu) => {
        editor.update(() => {
          if (node === null || !options.includes(option) || node.getTextContent() !== trigger + query) return;
          const reference = $createReferenceNode(option.reference);
          const trailingSpace = $createTextNode(" ");
          node.replace(reference);
          reference.insertAfter(trailingSpace);
          trailingSpace.selectEnd();
        });
        closeMenu();
      }}
      menuRenderFn={(anchor, {
        selectedIndex,
        selectOptionAndCleanUp,
        setHighlightedIndex,
      }) => anchor.current === null ? null : localizedTypeaheadPortal(anchor.current, anchorClassName, title,
        <div
          className="z-50 w-[min(28rem,calc(100vw-2rem))] overflow-hidden rounded-xl border bg-[var(--popover)] shadow-2xl"
          style={{ transform: "translateY(calc(-100% - 2.25rem))" }}
          role="presentation"
          data-reference-typeahead={kind}
        >
          <div className="flex items-center justify-between gap-3 border-b px-3 py-2">
            <span className="text-xs font-semibold">{title}</span>
            <span className="text-xs text-[var(--muted-foreground)]">
              {config.copy.keyboardHint}
            </span>
          </div>
          {options.length === 0 ? (
            <div className="flex items-center gap-2 px-3 py-3 text-xs text-[var(--muted-foreground)]" role="status">
              {status === "loading" ? <LoaderCircle className="size-3.5 animate-spin" /> : null}
              <span>{menuStatus}</span>
            </div>
          ) : (
            <div className="max-h-64 overflow-y-auto p-1">
              {options.map((option, index) => (
                <button
                  key={option.key}
                  ref={option.setRefElement}
                  type="button"
                  role="option"
                  aria-selected={selectedIndex === index}
                  className={`flex w-full items-start gap-2.5 rounded-lg px-2.5 py-2 text-left outline-none ${selectedIndex === index ? "bg-[var(--accent)]" : "hover:bg-[var(--accent)]"}`}
                  onMouseEnter={() => setHighlightedIndex(index)}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => selectOptionAndCleanUp(option)}
                >
                  <ReferenceIcon reference={option.reference} />
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-xs font-medium">
                      {referenceMarker(option.reference)}{option.reference.label}
                    </span>
                    <span className="mt-0.5 block truncate font-mono text-xs text-[var(--muted-foreground)]">
                      {referenceDetail(option.reference)}
                    </span>
                  </span>
                </button>
              ))}
            </div>
          )}
        </div>,
      )}
    />
  );
}

/** Lexical creates the actual listbox imperatively, so localize that owner. */
function localizedTypeaheadPortal(
  anchor: HTMLElement,
  anchorClassName: string,
  title: string,
  children: ReactNode,
): ReactPortal {
  anchor.ownerDocument.querySelectorAll(`.${anchorClassName}`).forEach((candidate) => {
    if (candidate !== anchor) candidate.remove();
  });
  anchor.setAttribute("aria-label", title);
  anchor.setAttribute("aria-hidden", "false");
  return createPortal(children, anchor);
}

function ReferenceIcon({ reference }: { readonly reference: PromptReference }) {
  if (reference.type === "directory") {
    return <Folder className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" />;
  }
  if (reference.type === "skill") {
    return <Sparkles className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" />;
  }
  return <File className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" />;
}

function referenceMarker(reference: PromptReference): "@" | "$" {
  return reference.type === "skill" ? "$" : "@";
}

function referenceDetail(reference: PromptReference): string {
  switch (reference.type) {
    case "file":
    case "directory":
    case "symbol":
    case "diagnostic":
      return reference.path;
    case "skill":
      return reference.description ?? reference.skillId;
    case "artifact":
      return reference.uri;
    case "diff":
      return reference.changeSetId;
    case "review-comment":
      return `${reference.runId}:${reference.patchDigest}`;
  }
}
