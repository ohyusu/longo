import type { QuestionRow } from "@ohyusu/longo-app-client/projection";
import { CircleHelp, LoaderCircle } from "lucide-react";
import { useEffect, useRef, useState, type KeyboardEvent } from "react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function QuestionDock({
  questions,
  submittingInteractionId,
  onAnswer,
}: {
  readonly questions: readonly QuestionRow[];
  readonly submittingInteractionId: string;
  readonly onAnswer: (interactionId: string, answer: string) => void;
}) {
  const i18n = useProductI18n();
  const active = questions[0];
  const [answer, setAnswer] = useState("");
  const optionRefs = useRef<Array<HTMLButtonElement | null>>([]);

  useEffect(() => setAnswer(""), [active?.interactionId]);
  if (active === undefined) return null;

  const submitting = submittingInteractionId === active.interactionId;
  const exactOption = active.options.includes(answer);
  const valid = answer.trim().length > 0
    && (active.allowFreeText || exactOption);
  const moveOptionFocus = (event: KeyboardEvent<HTMLButtonElement>, index: number) => {
    let next = index;
    if (event.key === "ArrowRight" || event.key === "ArrowDown") {
      next = (index + 1) % active.options.length;
    } else if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
      next = (index - 1 + active.options.length) % active.options.length;
    } else if (event.key === "Home") {
      next = 0;
    } else if (event.key === "End") {
      next = active.options.length - 1;
    } else {
      return;
    }
    event.preventDefault();
    setAnswer(active.options[next]!);
    optionRefs.current[next]?.focus();
  };

  return (
    <section
      className="mx-auto mb-2 w-[calc(100%_-_2rem)] max-w-[50rem] rounded-xl border border-[var(--warning)]/35 bg-[var(--warning)]/8 p-3 shadow-sm"
      aria-label={i18n.t("question.dock.label")}
      data-question-dock
      data-question-session-id={active.sessionId}
    >
      <div className="flex items-start gap-2.5">
        <span className="mt-0.5 grid size-7 shrink-0 place-items-center rounded-full bg-[var(--warning)]/12 text-[var(--warning)]">
          <CircleHelp className="size-4" aria-hidden="true" />
        </span>
        <div className="min-w-0 flex-1">
          <div className="flex items-center justify-between gap-3">
            <h2 className="m-0 text-xs font-semibold">{i18n.t("question.dock.title")}</h2>
            {questions.length > 1 && (
              <span className="text-xs text-[var(--muted-foreground)]">
                {i18n.t("question.dock.remaining", { count: questions.length })}
              </span>
            )}
          </div>
          <p className="mb-0 mt-1 text-sm leading-5">{active.question}</p>
          {active.options.length > 0 && (
            <div className="mt-2 flex flex-wrap gap-1.5" role="radiogroup" aria-label={i18n.t("question.options.label")}>
              {active.options.map((option, index) => (
                <button
                  key={option}
                  type="button"
                  ref={(element) => { optionRefs.current[index] = element; }}
                  className={cx(
                    "rounded-lg border px-2.5 py-1.5 text-left text-xs outline-none transition-colors focus-visible:ring-2 focus-visible:ring-[var(--ring)]",
                    answer === option
                      ? "border-[var(--primary)] bg-[var(--primary)]/10 text-[var(--foreground)]"
                      : "bg-[var(--card)] hover:border-[var(--primary)]/35 hover:bg-[var(--accent)]",
                  )}
                  role="radio"
                  aria-checked={answer === option}
                  tabIndex={answer === option || (!exactOption && index === 0) ? 0 : -1}
                  disabled={submitting}
                  onClick={() => setAnswer(option)}
                  onKeyDown={(event) => moveOptionFocus(event, index)}
                >
                  {option}
                </button>
              ))}
            </div>
          )}
          {active.allowFreeText && (
            <textarea
              className="mt-2 min-h-16 w-full resize-y rounded-lg border bg-[var(--card)] px-2.5 py-2 text-xs leading-5 outline-none placeholder:text-[var(--muted-foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
              aria-label={i18n.t("question.answer.label")}
              placeholder={i18n.t("question.answer.placeholder")}
              maxLength={4_096}
              value={answer}
              disabled={submitting}
              onChange={(event) => setAnswer(event.currentTarget.value)}
              onKeyDown={(event) => {
                if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
                if ((event.metaKey || event.ctrlKey) && event.key === "Enter" && valid && !submitting) {
                  event.preventDefault();
                  onAnswer(active.interactionId, answer);
                }
              }}
            />
          )}
          <div className="mt-2 flex items-center justify-between gap-3">
            <span className="text-xs text-[var(--muted-foreground)]">
              {i18n.t("question.answer.hint")}
            </span>
            <Button
              variant="primary"
              size="sm"
              disabled={!valid || submitting}
              onClick={() => onAnswer(active.interactionId, answer)}
            >
              {submitting && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
              {i18n.t(submitting ? "question.answer.submitting" : "question.answer.submit")}
            </Button>
          </div>
        </div>
      </div>
    </section>
  );
}
