import type { QuestionRow } from "@ohyusu/longo-app-client/projection";
import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { QuestionDock } from "@/product/interaction/question-dock";

describe("QuestionDock", () => {
  test.each([{ isComposing: true }, { keyCode: 229 }])("keeps an IME answer draft until an explicit post-composition submission (%j)", (composition) => {
    const onAnswer = vi.fn();
    render(<ProductI18nProvider locale="zh-CN">
      <QuestionDock questions={[question()]} submittingInteractionId="" onAnswer={onAnswer} />
    </ProductI18nProvider>);
    const input = screen.getByRole("textbox") as HTMLTextAreaElement;
    fireEvent.change(input, { target: { value: "  保留输入内容  " } });
    for (const modifier of [{ ctrlKey: true }, { metaKey: true }]) {
      fireEvent.keyDown(input, { key: "Enter", ...modifier, ...composition });
    }
    expect(onAnswer).not.toHaveBeenCalled();
    expect(input.value).toBe("  保留输入内容  ");
    fireEvent.keyDown(input, { key: "Enter", ctrlKey: true });
    expect(onAnswer).toHaveBeenCalledExactlyOnceWith("question-exact", "  保留输入内容  ");
  });

  test("settles only an explicit answer and explains that it grants no authority", async () => {
    const onAnswer = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <QuestionDock
          questions={[question()]}
          submittingInteractionId=""
          onAnswer={onAnswer}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByText(/不会授权工具操作/u)).toBeTruthy();
    expect(document.querySelector("[data-question-dock]")
      ?.getAttribute("data-question-session-id")).toBe("session-one");
    expect(screen.getByRole("button", { name: "回答并继续" }).hasAttribute("disabled"))
      .toBe(true);
    expect(screen.getByRole("radiogroup", { name: "可选答案" })).toBeTruthy();
    await userEvent.click(screen.getByRole("radio", { name: "保持现有重试次数" }));
    await userEvent.click(screen.getByRole("button", { name: "回答并继续" }));

    expect(onAnswer).toHaveBeenCalledTimes(1);
    expect(onAnswer).toHaveBeenCalledWith("question-exact", "保持现有重试次数");
  });

  test("preserves the exact selected option when submitting", async () => {
    const onAnswer = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <QuestionDock
          questions={[{ ...question(), options: [" Keep javac ", "Use Maven"], allowFreeText: false }]}
          submittingInteractionId=""
          onAnswer={onAnswer}
        />
      </ProductI18nProvider>,
    );

    await userEvent.click(screen.getByRole("radio", { name: "Keep javac" }));
    await userEvent.click(screen.getByRole("button", { name: "回答并继续" }));

    expect(onAnswer).toHaveBeenCalledExactlyOnceWith("question-exact", " Keep javac ");
  });

  test("preserves the exact typed answer on keyboard submission", async () => {
    const onAnswer = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <QuestionDock questions={[question()]} submittingInteractionId="" onAnswer={onAnswer} />
      </ProductI18nProvider>,
    );

    await userEvent.type(screen.getByRole("textbox"), "  original answer  ");
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(onAnswer).toHaveBeenCalledExactlyOnceWith("question-exact", "  original answer  ");
  });

  test("does not accept arbitrary text when free-form answers are forbidden", async () => {
    const onAnswer = vi.fn();
    render(
      <ProductI18nProvider locale="en-US">
        <QuestionDock
          questions={[{ ...question(), allowFreeText: false }]}
          submittingInteractionId=""
          onAnswer={onAnswer}
        />
      </ProductI18nProvider>,
    );

    expect(screen.queryByRole("textbox", { name: "Your answer" })).toBeNull();
    await userEvent.click(screen.getByRole("radio", { name: "Adjust to 5 attempts" }));
    await userEvent.click(screen.getByRole("button", { name: "Answer and continue" }));
    expect(onAnswer).toHaveBeenCalledWith("question-exact", "Adjust to 5 attempts");
  });

  test("uses native single-choice semantics and arrow-key navigation", async () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <QuestionDock questions={[question()]} submittingInteractionId="" onAnswer={vi.fn()} />
      </ProductI18nProvider>,
    );

    const first = screen.getByRole("radio", { name: "保持现有重试次数" });
    const second = screen.getByRole("radio", { name: "Adjust to 5 attempts" });
    expect(first.getAttribute("aria-checked")).toBe("false");
    expect(first.getAttribute("tabindex")).toBe("0");
    expect(second.getAttribute("tabindex")).toBe("-1");

    first.focus();
    await userEvent.keyboard("{ArrowRight}");
    expect(document.activeElement).toBe(second);
    expect(first.getAttribute("aria-checked")).toBe("false");
    expect(second.getAttribute("aria-checked")).toBe("true");
    expect(second.getAttribute("tabindex")).toBe("0");

    await userEvent.keyboard("{Home}");
    expect(document.activeElement).toBe(first);
    expect(first.getAttribute("aria-checked")).toBe("true");
  });
});

function question(): QuestionRow {
  return {
    id: "question:exact",
    kind: "question",
    sessionId: "session-one",
    runId: "run-one",
    occurredAt: "2026-08-22T12:00:00Z",
    interactionId: "question-exact",
    question: "Should retries remain unchanged?",
    options: ["保持现有重试次数", "Adjust to 5 attempts"],
    allowFreeText: true,
    expiresAt: "2026-08-22T13:00:00Z",
    status: "pending",
  };
}
