import type { ProductModelProfileOption } from "@ohyusu/longo-app-client/client";
import { ChevronDown } from "lucide-react";
import { useEffect, useState } from "react";
import { reasoningEffortLabel, useProductI18n } from "@/product/i18n/product-i18n";
import { productModelLabel } from "@/product/model/model-profile-presentation";
import { loadModelProfileMenu } from "./model-profile-menu-loader";

/**
 * Keeps the nested model picker and its positioning runtime out of first paint.
 * Pointer and keyboard intent preload the feature; the activating click is
 * preserved by mounting the real menu already open.
 */
export function DeferredModelProfileMenu({
  profiles,
  selectedProfile,
  selectedProfileAvailable,
  existingSession,
  onProfileChange,
}: {
  readonly profiles: readonly ProductModelProfileOption[];
  readonly selectedProfile: ProductModelProfileOption;
  readonly selectedProfileAvailable: boolean;
  readonly existingSession: boolean;
  readonly onProfileChange: (profileId: string) => void;
}) {
  const i18n = useProductI18n();
  const [Menu, setMenu] = useState<typeof import("./model-profile-menu").ModelProfileMenu>();
  const [activated, setActivated] = useState(false);
  const [failed, setFailed] = useState(false);
  const presentation = useModelTriggerPresentation(selectedProfile, selectedProfileAvailable, existingSession);
  useEffect(() => {
    if (!activated || Menu !== undefined) return;
    let current = true;
    void loadModelProfileMenu().then((module) => {
      if (current) setMenu(() => module.ModelProfileMenu);
    }, () => {
      if (!current) return;
      setFailed(true);
      setActivated(false);
    });
    return () => { current = false; };
  }, [activated, Menu]);

  if (Menu === undefined) {
    return (
      <ModelMenuTrigger
        {...presentation}
        busy={activated}
        {...(failed ? { error: i18n.t("composer.profile.loadFailed") } : {})}
        onPreload={() => {
          if (!failed && !activated) void loadModelProfileMenu().catch(() => undefined);
        }}
        onActivate={() => {
          setFailed(false);
          setActivated(true);
        }}
      />
    );
  }

  return (
    <Menu
      profiles={profiles}
      selectedProfile={selectedProfile}
      selectedProfileAvailable={selectedProfileAvailable}
      existingSession={existingSession}
      onProfileChange={onProfileChange}
      defaultOpen
    />
  );
}

function useModelTriggerPresentation(
  selectedProfile: ProductModelProfileOption,
  selectedProfileAvailable: boolean,
  existingSession: boolean,
): { readonly label: string; readonly ariaLabel: string; readonly title: string; readonly unavailable: boolean; readonly unavailableLabel?: string } {
  const i18n = useProductI18n();
  const model = productModelLabel(selectedProfile.model);
  const effort = selectedProfile.reasoningEffort.length === 0
    ? ""
    : reasoningEffortLabel(i18n, selectedProfile.reasoningEffort);
  const label = effort.length === 0 ? model : `${model} · ${effort}`;
  return {
    label,
    ariaLabel: existingSession
      ? i18n.t(selectedProfileAvailable ? "composer.profile.current" : "composer.profile.currentUnavailable", { profile: label })
      : i18n.t("composer.profile.newTask"),
    title: `${label}\n${existingSession
      ? i18n.t(selectedProfileAvailable ? "composer.profile.help" : "composer.profile.unavailableHelp")
      : i18n.t("composer.profile.newTask")}`,
    unavailable: !selectedProfileAvailable,
    ...(selectedProfileAvailable ? {} : { unavailableLabel: i18n.t("composer.profile.unavailableShort") }),
  };
}

function ModelMenuTrigger({
  label,
  ariaLabel,
  title,
  unavailable = false,
  unavailableLabel,
  busy = false,
  error,
  onPreload,
  onActivate,
}: {
  readonly label: string;
  readonly ariaLabel: string;
  readonly title: string;
  readonly unavailable?: boolean;
  readonly unavailableLabel?: string;
  readonly busy?: boolean;
  readonly error?: string;
  readonly onPreload?: () => void;
  readonly onActivate?: () => void;
}) {
  return (
    <button
      type="button"
      className="inline-flex h-7 min-w-0 max-w-[15rem] items-center gap-1 rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--surface-raised)] px-2 text-xs font-medium text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:border-[var(--border-strong)] hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 @max-[44rem]:max-w-none @max-[44rem]:flex-1"
      aria-label={ariaLabel}
      aria-haspopup="menu"
      aria-busy={busy || undefined}
      disabled={busy}
      data-model-profile-unavailable={unavailable || undefined}
      title={error ?? title}
      data-composer-model
      onPointerEnter={onPreload}
      onFocus={onPreload}
      onClick={onActivate}
    >
      <span className="truncate">{label}</span>
      {error !== undefined && <span role="alert" className="text-[var(--warning-foreground)]">{error}</span>}
      {unavailable && unavailableLabel !== undefined ? (
        <span className="shrink-0 text-[0.6875rem] font-medium text-[var(--warning-foreground)]">{unavailableLabel}</span>
      ) : null}
      <ChevronDown aria-hidden="true" className="size-3 shrink-0" />
    </button>
  );
}
