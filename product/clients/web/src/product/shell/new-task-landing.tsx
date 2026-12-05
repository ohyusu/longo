import { GitBranch, Hammer, MessageCircle, Sparkles } from "lucide-react";
import type { ReactNode } from "react";
import { Button } from "@/foundation/ui/button";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function NewTaskLanding({
  workspaceName,
  branch,
  showStarters,
  onStarter,
  onBrowse,
  children,
}: {
  readonly workspaceName: string;
  readonly branch: string;
  readonly showStarters: boolean;
  readonly onStarter: (text: string) => void;
  readonly onBrowse: () => void;
  readonly children: ReactNode;
}) {
  const i18n = useProductI18n();
  const starters = [
    {
      kind: "understand" as const,
      title: i18n.t("newTask.starter.understand.title"),
      description: i18n.t("newTask.starter.understand.description"),
      prompt: i18n.t("newTask.starter.understand.prompt"),
    },
    {
      kind: "build" as const,
      title: i18n.t("newTask.starter.build.title"),
      description: i18n.t("newTask.starter.build.description"),
      prompt: i18n.t("newTask.starter.build.prompt"),
    },
  ];
  return (
    <div className="min-h-0 flex-1 overflow-y-auto px-6 py-10" data-timeline-scroll>
      <div className="mx-auto flex min-h-full w-full max-w-[50rem] flex-col items-center justify-center pb-[8vh]">
        <span
          aria-hidden="true"
          className="grid size-11 place-items-center rounded-xl border border-[color-mix(in_srgb,var(--brand)_18%,var(--border))] bg-[var(--brand-soft)] text-[var(--brand)]"
        >
          <Sparkles aria-hidden="true" className="size-5" />
        </span>
        <h1 className="mb-0 mt-4 text-center text-[1.5rem] font-semibold tracking-[-0.03em]">
          {i18n.t("newTask.title", { workspace: workspaceName })}
        </h1>
        <p className="mb-0 mt-2.5 max-w-xl text-center text-[0.875rem] leading-6 text-[var(--muted-foreground)]">
          {i18n.t("newTask.description")}
        </p>
        <p className="mb-0 mt-2 flex max-w-full items-center gap-1.5 rounded-full border border-[var(--border)]/60 bg-[var(--surface-raised)] px-2.5 py-1 text-xs text-[var(--muted-foreground)]">
          <GitBranch aria-hidden="true" className="size-3" />
          <span className="truncate">{workspaceName}{branch.length > 0 ? ` · ${branch}` : ""}</span>
        </p>
        <div className="mt-8 w-full">{children}</div>
        {showStarters && (
          <div className="mt-4 grid w-full gap-3 sm:grid-cols-2" aria-label={i18n.t("newTask.starters")}>
            {starters.map((starter) => (
              <button
                key={starter.kind}
                type="button"
                className="group rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--card)] p-3.5 text-left outline-none transition-colors duration-150 hover:border-[color-mix(in_srgb,var(--brand)_28%,var(--border))] hover:bg-[var(--surface-raised)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/60"
                onClick={() => onStarter(starter.prompt)}
              >
                <span className="flex items-center gap-2 text-[var(--foreground)]">
                  <StarterIcon kind={starter.kind} />
                  <span className="text-[0.8125rem] font-semibold">{starter.title}</span>
                </span>
                <span className="mt-1.5 block text-[0.75rem] leading-5 text-[var(--muted-foreground)] transition-colors group-hover:text-[color-mix(in_srgb,var(--foreground)_72%,transparent)]">
                  {starter.description}
                </span>
              </button>
            ))}
          </div>
        )}
        <Button className="mt-4" variant="ghost" size="sm" onClick={onBrowse}>
          {i18n.t("newTask.browse")}
        </Button>
      </div>
    </div>
  );
}

function StarterIcon({ kind }: { readonly kind: "understand" | "build" }) {
  const className = "size-4 text-[var(--brand)]";
  if (kind === "understand") return <MessageCircle aria-hidden="true" className={className} />;
  return <Hammer aria-hidden="true" className={className} />;
}
