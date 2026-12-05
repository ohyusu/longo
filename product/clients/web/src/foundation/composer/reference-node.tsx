import type { PromptReference } from "@ohyusu/longo-app-client/prompt";
import {
  DecoratorNode,
  type EditorConfig,
  type LexicalNode,
  type NodeKey,
  type SerializedLexicalNode,
  type Spread,
} from "lexical";
import type { JSX } from "react";

export type SerializedReferenceNode = Spread<{
  readonly reference: PromptReference;
}, SerializedLexicalNode>;

export class ReferenceNode extends DecoratorNode<JSX.Element> {
  __reference: PromptReference;

  static override getType(): string {
    return "compileflow-reference";
  }

  static override clone(node: ReferenceNode): ReferenceNode {
    return new ReferenceNode(node.__reference, node.__key);
  }

  static override importJSON(serialized: SerializedReferenceNode): ReferenceNode {
    return new ReferenceNode(serialized.reference);
  }

  constructor(reference: PromptReference, key?: NodeKey) {
    super(key);
    this.__reference = Object.freeze({ ...reference });
  }

  override exportJSON(): SerializedReferenceNode {
    return {
      ...super.exportJSON(),
      type: "compileflow-reference",
      version: 1,
      reference: this.__reference,
    };
  }

  override createDOM(_config: EditorConfig): HTMLElement {
    return document.createElement("span");
  }

  override updateDOM(): false {
    return false;
  }

  override isInline(): true {
    return true;
  }

  getReference(): PromptReference {
    return this.getLatest().__reference;
  }

  override getTextContent(): string {
    return `${referenceMarker(this.__reference)}${this.__reference.label}`;
  }

  override decorate(): JSX.Element {
    const detail = this.__reference.type === "review-comment"
      ? this.__reference.text.trim()
      : "";
    return (
      <span
        contentEditable={false}
        data-reference-type={this.__reference.type}
        {...(detail.length === 0 ? {} : { title: detail, "aria-label": `${this.__reference.label}: ${detail}` })}
        className="mx-0.5 inline-flex items-center rounded-md border border-[var(--primary)]/30 bg-[var(--primary)]/10 px-1.5 py-0.5 align-baseline text-[0.85em] font-medium text-[var(--primary)]"
      >
        {referenceMarker(this.__reference)}{this.__reference.label}
      </span>
    );
  }
}

function referenceMarker(reference: PromptReference): "@" | "$" {
  return reference.type === "skill" ? "$" : "@";
}

export function $createReferenceNode(reference: PromptReference): ReferenceNode {
  return new ReferenceNode(reference);
}

export function $isReferenceNode(node: LexicalNode | null | undefined): node is ReferenceNode {
  return node instanceof ReferenceNode;
}
