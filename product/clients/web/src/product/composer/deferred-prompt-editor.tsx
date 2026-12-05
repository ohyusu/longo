import type { ComponentProps } from "react";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { DeferredFeatureFailure } from "@/product/loading/deferred-feature-failure";

type PromptEditorProps = ComponentProps<typeof import("@/foundation/composer/prompt-editor").PromptEditor>;

export const DeferredPromptEditor = createDeferredComponent<PromptEditorProps>(
  () => import("@/foundation/composer/prompt-editor").then((module) => module.PromptEditor),
  {
    pending: (props) => <PromptEditorFallback {...props} pending />,
    failed: (props, onRetry) => <>
      <PromptEditorFallback {...props} />
      <DeferredFeatureFailure label={props.ariaLabel} onRetry={onRetry} />
    </>,
  },
);

function PromptEditorFallback({
  initialDraft: draft, ariaLabel, placeholder, pending = false,
}: PromptEditorProps & { readonly pending?: boolean }) {
  const i18n = useProductI18n();
  return <div
    aria-label={ariaLabel}
    data-composer-loading="true"
    className="min-h-20 px-3 py-2.5 text-sm leading-6 text-[var(--foreground)]"
  >
    {draft.parts.length > 0 ? (
      <p className="m-0 min-h-6 whitespace-pre-wrap">
        {draft.parts.map((part, index) => part.type === "text" ? (
          <span key={`text-${index}`}>{part.text}</span>
        ) : (
          <span
            key={`${part.reference.id}-${index}`}
            className="mx-0.5 inline-flex rounded-[var(--radius-sm)] bg-[var(--brand-soft)] px-1.5 text-[0.78rem] font-medium text-[var(--brand)]"
          >
            {part.reference.label}
          </span>
        ))}
      </p>
    ) : (
      <>
        <span aria-hidden="true" className="text-[var(--muted-foreground)]">{placeholder}</span>
        {pending && <span role="status" aria-live="polite" className="sr-only">{i18n.t("composer.loading")}</span>}
      </>
    )}
  </div>;
}
