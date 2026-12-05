import type { PromptEditorHandle } from "@/foundation/composer/prompt-editor";
import { PromptEditor } from "@/foundation/composer/prompt-editor";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { createRef, StrictMode, useLayoutEffect } from "react";
import { describe, expect, test, vi } from "vitest";

describe("PromptEditor", () => {
  test("uses the committed submit intent before passive effects run", async () => {
    const previous = vi.fn();
    const current = vi.fn();
    function Probe({ ready }: { ready: boolean }) {
      useLayoutEffect(() => {
        if (ready) screen.getByRole("textbox").dispatchEvent(new KeyboardEvent("keydown", {
          key: "Enter", code: "Enter", keyCode: 13, bubbles: true, cancelable: true,
        }));
      }, [ready]);
      return null;
    }
    const content = (ready: boolean) => <>
      <PromptEditor ariaLabel="Task composer" initialDraft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        placeholder="Task" onDraftChange={vi.fn()} onSubmitRequest={ready ? current : previous} onLargePaste={vi.fn()} />
      <Probe ready={ready} />
    </>;
    const view = render(content(false));
    await act(async () => { screen.getByRole("textbox").focus(); });
    view.rerender(content(true));
    expect(previous).not.toHaveBeenCalled();
    expect(current).toHaveBeenCalledOnce();
  });

  test("does not retain closed typeahead listboxes in the document", async () => {
    render(
      <StrictMode>
        <PromptEditor
          ariaLabel="Task composer"
          initialDraft={{ version: 1, parts: [], attachments: [], metadata: {} }}
          placeholder="Task"
          onDraftChange={vi.fn()}
          onSubmitRequest={vi.fn()}
          onLargePaste={vi.fn()}
          referenceTypeahead={{
            search: vi.fn().mockResolvedValue([]),
            copy: {
              workspaceTitle: "Files and folders",
              skillTitle: "Skills",
              searching: "Searching",
              prompt: "Start typing",
              noResults: "No results",
              failed: "Search failed",
              keyboardHint: "Arrows to move · Enter to add",
            },
          }}
        />
      </StrictMode>,
    );

    await waitFor(() => {
      expect(document.querySelectorAll('[role="listbox"][aria-label="Typeahead menu"]')).toHaveLength(0);
      expect(document.querySelectorAll('[class^="compileflow-reference-typeahead-"]')).toHaveLength(0);
    });
  });

  test("renders an editor-independent reference from the initial draft", async () => {
    render(
      <PromptEditor
        ariaLabel="Task composer"
        initialDraft={{
          version: 1,
          parts: [{
            type: "reference",
            reference: {
              id: `workspace-ref:${"b".repeat(64)}`,
              type: "file",
              label: "Initial.java",
              path: "src/Initial.java",
            },
          }],
          attachments: [],
          metadata: {},
        }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={vi.fn()}
        onLargePaste={vi.fn()}
      />,
    );
    expect(await screen.findByText("@Initial.java")).toBeTruthy();
  });

  test("appends a reference after focus moved outside the editor", async () => {
    const editor = createRef<PromptEditorHandle>();
    render(
      <PromptEditor
        ariaLabel="Task composer"
        ref={editor}
        initialDraft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={vi.fn()}
        onLargePaste={vi.fn()}
      />,
    );

    expect(editor.current).not.toBeNull();
    await act(async () => {
      editor.current?.insertReference({
        id: `workspace-ref:${"a".repeat(64)}`,
        type: "file",
        label: "OrderService.java",
        path: "src/main/java/OrderService.java",
      });
    });
    expect(await screen.findByText("@OrderService.java")).toBeTruthy();
  });

  test("routes modified Enter to the alternate running-work action", async () => {
    const onSubmitRequest = vi.fn();
    const onAlternateSubmitRequest = vi.fn();
    render(
      <PromptEditor
        ariaLabel="Task composer"
        initialDraft={{
          version: 1,
          parts: [{ type: "text", text: "follow up" }],
          attachments: [],
          metadata: {},
        }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={onSubmitRequest}
        onAlternateSubmitRequest={onAlternateSubmitRequest}
        onLargePaste={vi.fn()}
      />,
    );

    const editor = screen.getByRole("textbox", { name: "Task composer" });
    fireEvent.keyDown(editor, { key: "Enter", code: "Enter", metaKey: true });
    expect(onAlternateSubmitRequest).toHaveBeenCalledTimes(1);
    expect(onSubmitRequest).not.toHaveBeenCalled();

    fireEvent.keyDown(editor, { key: "Enter", code: "Enter" });
    expect(onSubmitRequest).toHaveBeenCalledTimes(1);
  });

  test("does not submit an IME confirmation Enter across the WebKit composition-end gap", async () => {
    const onSubmitRequest = vi.fn();
    const now = vi.spyOn(Date, "now").mockReturnValue(1_000);
    render(
      <PromptEditor
        ariaLabel="Task composer"
        initialDraft={{
          version: 1,
          parts: [{ type: "text", text: "中文输入" }],
          attachments: [],
          metadata: {},
        }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={onSubmitRequest}
        onLargePaste={vi.fn()}
      />,
    );

    const editor = screen.getByRole("textbox", { name: "Task composer" });
    fireEvent.compositionStart(editor);
    fireEvent.keyDown(editor, { key: "Enter", code: "Enter" });
    fireEvent.compositionEnd(editor);
    fireEvent.keyDown(editor, { key: "Enter", code: "Enter" });
    fireEvent.keyDown(editor, { key: "Enter", code: "Enter", keyCode: 229 });
    expect(onSubmitRequest).not.toHaveBeenCalled();

    now.mockReturnValue(1_101);
    fireEvent.keyDown(editor, { key: "Enter", code: "Enter" });
    expect(onSubmitRequest).toHaveBeenCalledTimes(1);
    now.mockRestore();
  });

  test("browses Java-projected prompt history and restores the unfinished draft", async () => {
    render(
      <PromptEditor
        ariaLabel="Task composer"
        history={["latest accepted prompt", "older accepted prompt"]}
        initialDraft={{
          version: 1,
          parts: [{ type: "text", text: "unfinished draft" }],
          attachments: [],
          metadata: {},
        }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={vi.fn()}
        onLargePaste={vi.fn()}
      />,
    );

    const editor = screen.getByRole("textbox", { name: "Task composer" });
    const firstText = editor.querySelector("p")?.firstChild;
    expect(firstText).not.toBeNull();
    const selection = document.getSelection();
    const range = document.createRange();
    range.setStart(firstText!, 0);
    range.collapse(true);
    selection?.removeAllRanges();
    selection?.addRange(range);

    fireEvent.keyDown(editor, { key: "ArrowUp", code: "ArrowUp" });
    await waitFor(() => expect(editor.textContent).toBe("latest accepted prompt"));
    fireEvent.keyDown(editor, { key: "ArrowUp", code: "ArrowUp" });
    await waitFor(() => expect(editor.textContent).toBe("older accepted prompt"));
    fireEvent.keyDown(editor, { key: "ArrowDown", code: "ArrowDown" });
    await waitFor(() => expect(editor.textContent).toBe("latest accepted prompt"));
    fireEvent.keyDown(editor, { key: "ArrowDown", code: "ArrowDown" });
    await waitFor(() => expect(editor.textContent).toBe("unfinished draft"));
  });

  test("renders a Skill as a skill token without changing its domain reference", async () => {
    render(
      <PromptEditor
        ariaLabel="Task composer"
        initialDraft={{
          version: 1,
          parts: [{
            type: "reference",
            reference: {
              id: `skill-ref:${"c".repeat(64)}`,
              type: "skill",
              label: "java-review",
              skillId: "java-review",
            },
          }],
          attachments: [],
          metadata: {},
        }}
        placeholder="Task"
        onDraftChange={vi.fn()}
        onSubmitRequest={vi.fn()}
        onLargePaste={vi.fn()}
      />,
    );
    expect(await screen.findByText("$java-review")).toBeTruthy();
  });
});
