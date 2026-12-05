import type { ProductModelProfileOption } from "@ohyusu/longo-app-client/client";
import { Check, ChevronDown, ChevronRight } from "lucide-react";
import { Fragment } from "react";
import { Menu } from "@/foundation/ui/menu";
import {
  reasoningEffortDescription,
  reasoningEffortLabel,
  useProductI18n,
} from "@/product/i18n/product-i18n";
import {
  modelProfileCapabilityLabel,
  modelProfilePricingLabel,
  productModelLabel,
  productProviderLabel,
} from "@/product/model/model-profile-presentation";

const popupClassName = "origin-[var(--transform-origin)] rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--popover)] p-1 text-[var(--popover-foreground)] shadow-[var(--shadow-3)] outline-none";
const submenuTriggerClassName = "grid min-h-10 cursor-default grid-cols-[4.5rem_minmax(0,1fr)_1rem] items-center gap-2 rounded-[var(--radius-sm)] px-2.5 text-[0.8125rem] outline-none transition-colors data-[highlighted]:bg-[var(--accent)]";
const radioItemClassName = "grid min-h-9 cursor-default grid-cols-[1rem_minmax(0,1fr)] items-center gap-2 rounded-[var(--radius-sm)] px-2 outline-none transition-colors data-[highlighted]:bg-[var(--accent)]";

export function ModelProfileMenu({
  profiles,
  selectedProfile,
  selectedProfileAvailable = true,
  existingSession,
  onProfileChange,
  defaultOpen = false,
}: {
  readonly profiles: readonly ProductModelProfileOption[];
  readonly selectedProfile: ProductModelProfileOption;
  readonly selectedProfileAvailable?: boolean;
  readonly existingSession: boolean;
  readonly onProfileChange: (profileId: string) => void;
  readonly defaultOpen?: boolean;
}) {
  const i18n = useProductI18n();
  const models = modelPickerProfiles(profiles, selectedProfile);
  const efforts = profiles.filter((profile) => profile.provider === selectedProfile.provider
    && profile.model === selectedProfile.model
    && profile.reasoningEffort.length > 0);
  const selectedModelKey = modelProfileKey(selectedProfile);
  const modelLabel = productModelLabel(selectedProfile.model);
  const effortLabel = selectedProfile.reasoningEffort.length === 0
    ? i18n.t("composer.profile.reasoningFixed")
    : reasoningEffortLabel(i18n, selectedProfile.reasoningEffort);
  const baseTriggerLabel = selectedProfile.reasoningEffort.length === 0
    ? modelLabel
    : `${modelLabel} · ${effortLabel}`;
  const triggerLabel = selectedProfileAvailable
    ? baseTriggerLabel
    : `${baseTriggerLabel} · ${i18n.t("composer.profile.unavailableShort")}`;
  const ariaLabel = existingSession
    ? i18n.t(selectedProfileAvailable ? "composer.profile.current" : "composer.profile.currentUnavailable", { profile: triggerLabel })
    : i18n.t("composer.profile.newTask");

  return (
    <Menu.Root defaultOpen={defaultOpen}>
      <Menu.Trigger
        className="inline-flex h-7 min-w-0 max-w-[15rem] items-center gap-1 rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--surface-raised)] px-2 text-xs font-medium text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:border-[var(--border-strong)] hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 @max-[44rem]:max-w-none @max-[44rem]:flex-1"
        aria-label={ariaLabel}
        title={`${triggerLabel}\n${existingSession ? i18n.t("composer.profile.help") : i18n.t("composer.profile.newTask")}`}
        data-composer-model
      >
        <span className="truncate">{triggerLabel}</span>
        <ChevronDown aria-hidden="true" className="size-3 shrink-0" />
      </Menu.Trigger>
      <Menu.Portal>
        <Menu.Positioner side="top" align="start" sideOffset={6} collisionPadding={12} className="z-50 outline-none">
          <Menu.Popup className={`${popupClassName} w-[min(18rem,calc(100vw-1.5rem))]`}>
            <Menu.SubmenuRoot>
              <Menu.SubmenuTrigger
                className={submenuTriggerClassName}
                aria-label={i18n.t("composer.profile.fieldValue", {
                  field: i18n.t("composer.profile.model"),
                  value: modelLabel,
                })}
              >
                <span className="font-medium">{i18n.t("composer.profile.model")}</span>
                <span className="truncate text-right text-[var(--muted-foreground)]">{modelLabel}</span>
                <ChevronRight aria-hidden="true" className="size-3.5 text-[var(--muted-foreground)]" />
              </Menu.SubmenuTrigger>
              <Menu.Portal>
                <Menu.Positioner
                  side="right"
                  align="start"
                  sideOffset={4}
                  alignOffset={-4}
                  collisionPadding={12}
                  className="z-50 outline-none"
                >
                  <Menu.Popup className={`${popupClassName} max-h-[min(24rem,calc(100vh-2rem))] w-[min(22rem,calc(100vw-1.5rem))] overflow-y-auto`}>
                    <Menu.RadioGroup
                      aria-label={i18n.t("composer.profile.model")}
                      value={selectedModelKey}
                      onValueChange={(value) => {
                        const profile = models.find((candidate) => modelProfileKey(candidate) === String(value));
                        if (profile !== undefined) onProfileChange(profile.profileId);
                      }}
                    >
                      {models.map((profile, index) => {
                        const provider = productProviderLabel(i18n, profile.provider);
                        const previousProvider = models[index - 1]?.provider;
                        const capability = modelProfileCapabilityLabel(i18n, profile, {
                          includeReasoning: false,
                        });
                        const pricing = modelProfilePricingLabel(i18n, profile);
                        const label = productModelLabel(profile.model);
                        return (
                          <Fragment key={modelProfileKey(profile)}>
                            {profile.provider !== previousProvider ? (
                              <div
                                role="presentation"
                                className="px-2 pb-1 pt-2 text-[0.6875rem] font-medium text-[var(--muted-foreground)] first:pt-1.5"
                              >
                                {provider}
                              </div>
                            ) : null}
                            <Menu.RadioItem
                              value={modelProfileKey(profile)}
                              label={label}
                              aria-label={`${label} · ${capability}${pricing === undefined ? "" : ` · ${pricing}`}${profile.profileId === selectedProfile.profileId && !selectedProfileAvailable ? ` · ${i18n.t("composer.profile.unavailableShort")}` : ""}`}
                              disabled={profile.profileId === selectedProfile.profileId && !selectedProfileAvailable}
                              closeOnClick
                              className={`${radioItemClassName} min-h-[3.5rem] items-start py-1.5`}
                            >
                              <span className="mt-0.5 block size-4" aria-hidden="true">
                                <Menu.RadioItemIndicator className="text-[var(--brand)]">
                                  <Check className="size-3.5" />
                                </Menu.RadioItemIndicator>
                              </span>
                              <span className="min-w-0">
                                <span className="block truncate text-[0.8125rem] font-medium">{label}</span>
                                <span
                                  className="block whitespace-normal break-keep text-[0.6875rem] leading-4 text-[var(--muted-foreground)]"
                                  title={capability}
                                  data-model-profile-capability
                                >
                                  {capability}
                                </span>
                                {pricing === undefined ? null : (
                                  <span
                                    className="block whitespace-normal break-keep text-[0.6875rem] leading-4 text-[var(--muted-foreground)]"
                                    title={pricing}
                                    data-model-profile-pricing
                                  >
                                    {pricing}
                                  </span>
                                )}
                              </span>
                            </Menu.RadioItem>
                          </Fragment>
                        );
                      })}
                    </Menu.RadioGroup>
                  </Menu.Popup>
                </Menu.Positioner>
              </Menu.Portal>
            </Menu.SubmenuRoot>

            {efforts.length > 0 ? (
              <Menu.SubmenuRoot>
                <Menu.SubmenuTrigger
                  className={submenuTriggerClassName}
                  aria-label={i18n.t("composer.profile.fieldValue", {
                    field: i18n.t("composer.profile.reasoning"),
                    value: effortLabel,
                  })}
                >
                  <span className="font-medium">{i18n.t("composer.profile.reasoning")}</span>
                  <span className="truncate text-right text-[var(--muted-foreground)]">{effortLabel}</span>
                  <ChevronRight aria-hidden="true" className="size-3.5 text-[var(--muted-foreground)]" />
                </Menu.SubmenuTrigger>
                <Menu.Portal>
                  <Menu.Positioner
                    side="right"
                    align="start"
                    sideOffset={4}
                    alignOffset={-4}
                    collisionPadding={12}
                    className="z-50 outline-none"
                  >
                    <Menu.Popup className={`${popupClassName} max-h-[min(25rem,calc(100vh-2rem))] w-[min(17.5rem,calc(100vw-1.5rem))] overflow-y-auto`}>
                      <Menu.RadioGroup
                        aria-label={i18n.t("composer.profile.reasoning")}
                        value={selectedProfile.reasoningEffort}
                        onValueChange={(value) => {
                          const profile = efforts.find((candidate) => candidate.reasoningEffort === String(value));
                          if (profile !== undefined) onProfileChange(profile.profileId);
                        }}
                      >
                        {efforts.map((profile, index) => {
                          const description = reasoningEffortDescription(i18n, profile.reasoningEffort);
                          const advanced = profile.reasoningEffort.toLowerCase() === "max" && index > 0;
                          return (
                            <Fragment key={profile.profileId}>
                              {advanced ? <Menu.Separator className="mx-2 my-1 h-px bg-[var(--border)]/70" /> : null}
                              <Menu.RadioItem
                                value={profile.reasoningEffort}
                                label={reasoningEffortLabel(i18n, profile.reasoningEffort)}
                                aria-label={reasoningEffortLabel(i18n, profile.reasoningEffort)}
                                closeOnClick
                                className={`${radioItemClassName} ${description.length > 0 ? "min-h-11 items-start py-1.5" : ""}`}
                              >
                                <span className="mt-0.5 block size-4" aria-hidden="true">
                                  <Menu.RadioItemIndicator className="text-[var(--brand)]">
                                    <Check className="size-3.5" />
                                  </Menu.RadioItemIndicator>
                                </span>
                                <span className="min-w-0">
                                  <span className="block text-[0.8125rem] font-medium">
                                    {reasoningEffortLabel(i18n, profile.reasoningEffort)}
                                  </span>
                                  {description.length > 0 ? (
                                    <span className="block whitespace-normal break-keep text-[0.6875rem] leading-4 text-[var(--muted-foreground)]">
                                      {description}
                                    </span>
                                  ) : null}
                                </span>
                              </Menu.RadioItem>
                            </Fragment>
                          );
                        })}
                      </Menu.RadioGroup>
                    </Menu.Popup>
                  </Menu.Positioner>
                </Menu.Portal>
              </Menu.SubmenuRoot>
            ) : (
              <Menu.Item
                disabled
                className={`${submenuTriggerClassName} opacity-60`}
                title={i18n.t("composer.profile.reasoningUnavailable")}
              >
                <span className="font-medium">{i18n.t("composer.profile.reasoning")}</span>
                <span className="col-span-2 truncate text-right text-[var(--muted-foreground)]">{effortLabel}</span>
              </Menu.Item>
            )}
            {existingSession ? (
              <>
                <Menu.Separator className="mx-2 my-1 h-px bg-[var(--border)]/70" />
                <p
                  className="m-0 px-2 py-1 text-[0.6875rem] leading-4 text-[var(--muted-foreground)]"
                  data-model-cache-switch-note
                >
                  {i18n.t("composer.profile.cacheSwitchNote")}
                </p>
              </>
            ) : null}
            {!selectedProfileAvailable ? (
              <p
                className="m-0 px-2 py-1 text-[0.6875rem] leading-4 text-[var(--warning-foreground)]"
                data-model-profile-unavailable
              >
                {i18n.t("composer.profile.unavailableDetail")}
              </p>
            ) : null}
          </Menu.Popup>
        </Menu.Positioner>
      </Menu.Portal>
    </Menu.Root>
  );
}

function modelProfileKey(profile: ProductModelProfileOption): string {
  return `${profile.provider}:${profile.model}`;
}

/** One row per model; changing models preserves effort when the target supports it. */
function modelPickerProfiles(
  profiles: readonly ProductModelProfileOption[],
  current: ProductModelProfileOption,
): readonly ProductModelProfileOption[] {
  const grouped = new Map<string, ProductModelProfileOption[]>();
  for (const profile of profiles) {
    const key = modelProfileKey(profile);
    grouped.set(key, [...(grouped.get(key) ?? []), profile]);
  }
  const currentKey = modelProfileKey(current);
  if (!grouped.has(currentKey)) grouped.set(currentKey, [current]);
  return [...grouped.values()].map((candidates) => {
    if (modelProfileKey(current) === modelProfileKey(candidates[0]!)) return current;
    return candidates.find((candidate) => candidate.reasoningEffort === current.reasoningEffort)
      ?? candidates.find((candidate) => candidate.reasoningEffort === "medium")
      ?? candidates.find((candidate) => candidate.reasoningEffort === "auto")
      ?? candidates[0]!;
  });
}
