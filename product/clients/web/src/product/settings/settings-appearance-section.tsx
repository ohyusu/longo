import { useSettingsI18n } from "@/product/i18n/settings-surface-i18n";
import type { ProductUiPreferences } from "@ohyusu/longo-app-client/client";
import {
  Bug,
  Check,
  Languages,
  ListCollapse,
  ListTree,
  Monitor,
  Moon,
  PanelLeft,
  PanelRight,
  Sun,
} from "lucide-react";
import type { CSSProperties, ReactNode } from "react";
import {
  normalizeProductPreferences,
  TASK_RAIL_MAX_WIDTH,
  TASK_RAIL_MIN_WIDTH,
} from "@/product/state/product-state";

export default function SettingsAppearanceSection({
  preferences,
  desktop,
  onPreferencesChange,
}: {
  readonly preferences: ProductUiPreferences;
  readonly desktop: boolean;
  readonly onPreferencesChange: (preferences: ProductUiPreferences) => void;
}) {
  const { t } = useSettingsI18n();
  const normalized = normalizeProductPreferences(preferences);
  return (
    <section aria-labelledby="appearance-title">
      <h2 id="appearance-title" className="mb-4 flex items-center gap-2 text-sm font-semibold">
        <Monitor className="size-3.5 text-[var(--primary)]" /> {t("settings.appearance")}
      </h2>
      <div className="grid gap-3">
        <div className="grid gap-4 rounded-xl border bg-[var(--card)] p-4">
          <PreferenceChoiceGroup
            label={t("settings.theme")}
            name="product-theme"
            value={preferences.theme}
            options={[
              { value: "SYSTEM", label: t("settings.system"), icon: <Monitor /> },
              { value: "DARK", label: t("settings.dark"), icon: <Moon /> },
              { value: "LIGHT", label: t("settings.light"), icon: <Sun /> },
            ]}
            onChange={(theme) => onPreferencesChange({ ...preferences, theme })}
          />
          <div className="h-px bg-[var(--border)]" aria-hidden="true" />
          <PreferenceChoiceGroup
            label={t("settings.language")}
            name="product-locale"
            value={preferences.locale}
            options={[
              { value: "", label: t("settings.system"), icon: <Languages /> },
              { value: "zh-CN", label: "简体中文", icon: <Languages /> },
              { value: "en-US", label: "English", icon: <Languages /> },
            ]}
            onChange={(locale) => onPreferencesChange({ ...preferences, locale })}
          />
          <div className="h-px bg-[var(--border)]" aria-hidden="true" />
          <PreferenceChoiceGroup
            label={t("settings.transcriptDisplay")}
            help={t("settings.transcriptDisplayDescription")}
            name="product-transcript-mode"
            value={normalized.transcriptMode}
            options={[
              {
                value: "NORMAL",
                label: t("transcript.mode.normal"),
                description: t("transcript.mode.normal.description"),
                icon: <ListTree />,
              },
              {
                value: "SUMMARY",
                label: t("transcript.mode.summary"),
                description: t("transcript.mode.summary.description"),
                icon: <ListCollapse />,
              },
              {
                value: "DIAGNOSTICS",
                label: t("transcript.mode.diagnostics"),
                description: t("transcript.mode.diagnostics.description"),
                icon: <Bug />,
              },
            ]}
            onChange={(transcriptMode) => onPreferencesChange({ ...normalized, transcriptMode })}
          />
        </div>
        <div className="grid gap-4 rounded-xl border bg-[var(--card)] p-4 sm:grid-cols-2">
          <PreferenceRange
            icon={<PanelLeft />}
            label={t("settings.sessionsWidthLabel")}
            valueLabel={t("settings.widthValue", { width: normalized.sessionWidth })}
            ariaLabel={t("settings.sessionsWidth", { width: normalized.sessionWidth })}
            min={TASK_RAIL_MIN_WIDTH}
            max={TASK_RAIL_MAX_WIDTH}
            value={normalized.sessionWidth}
            onChange={(sessionWidth) => onPreferencesChange({ ...normalized, sessionWidth })}
          />
          <PreferenceRange
            icon={<PanelRight />}
            label={t("settings.reviewWidthLabel")}
            valueLabel={t("settings.widthValue", { width: preferences.reviewWidth })}
            ariaLabel={t("settings.reviewWidth", { width: preferences.reviewWidth })}
            min={280}
            max={960}
            value={preferences.reviewWidth}
            onChange={(reviewWidth) => onPreferencesChange({ ...preferences, reviewWidth })}
          />
        </div>
        {desktop && (
          <label className="flex cursor-pointer items-start gap-3 rounded-xl border bg-[var(--card)] p-4 transition-colors hover:bg-[var(--surface-raised)] has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-[var(--ring)]">
            <input
              type="checkbox"
              checked={preferences.notifyWhenUnfocused}
              onChange={(event) => onPreferencesChange({
                ...preferences,
                notifyWhenUnfocused: event.target.checked,
              })}
              className="peer sr-only"
            />
            <span className="min-w-0">
              <span className="block text-xs font-medium text-[var(--foreground)]">{t("settings.notifications")}</span>
              <span className="mt-1 block text-xs leading-5 text-[var(--muted-foreground)]">{t("settings.notificationsDescription")}</span>
            </span>
            <span className="relative ml-auto mt-0.5 h-5 w-9 shrink-0 rounded-full border bg-[var(--secondary)] transition-colors peer-checked:border-[var(--primary)] peer-checked:bg-[var(--primary)] peer-checked:[&>span]:translate-x-4 peer-checked:[&>span]:bg-[var(--primary-foreground)]" aria-hidden="true">
              <span className="absolute left-0.5 top-0.5 size-3.5 rounded-full bg-[var(--muted-foreground)] shadow-sm transition-[transform,background-color]" />
            </span>
          </label>
        )}
      </div>
    </section>
  );
}

function PreferenceChoiceGroup<Value extends string>({
  label,
  help,
  name,
  value,
  options,
  onChange,
}: {
  readonly label: string;
  readonly help?: string;
  readonly name: string;
  readonly value: Value;
  readonly options: readonly {
    readonly value: Value;
    readonly label: string;
    readonly description?: string;
    readonly icon: ReactNode;
  }[];
  readonly onChange: (value: Value) => void;
}) {
  const detailed = options.some((option) => option.description !== undefined);
  return (
    <fieldset className="m-0 min-w-0 border-0 p-0">
      <legend className="mb-2 text-xs font-medium text-[var(--foreground)]">{label}</legend>
      {help !== undefined && (
        <p className="mb-3 text-xs leading-5 text-[var(--muted-foreground)]">{help}</p>
      )}
      <div className={detailed ? "grid grid-cols-1 gap-2 sm:grid-cols-2" : "grid grid-cols-3 gap-2"}>
        {options.map((option) => (
          <label
            key={option.value || "system"}
            className={`relative flex min-w-0 cursor-pointer gap-2 rounded-lg border bg-[var(--surface-raised)] px-3 py-2.5 text-xs text-[var(--muted-foreground)] transition-colors hover:text-[var(--foreground)] has-[:checked]:border-[var(--border-strong)] has-[:checked]:bg-[var(--accent)] has-[:checked]:text-[var(--foreground)] has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-[var(--ring)] ${detailed ? "items-start" : "items-center"}`}
          >
            <input
              type="radio"
              className="absolute inset-0 z-10 cursor-pointer opacity-0"
              name={name}
              value={option.value}
              checked={value === option.value}
              onChange={() => onChange(option.value)}
            />
            <span className="grid size-5 shrink-0 place-items-center [&>svg]:size-3.5" aria-hidden="true">{option.icon}</span>
            <span className="min-w-0 flex-1">
              <span className="block truncate font-medium">{option.label}</span>
              {option.description !== undefined && (
                <span className="mt-1 block text-[0.68rem] leading-4 text-[var(--muted-foreground)]">
                  {option.description}
                </span>
              )}
            </span>
            {value === option.value ? <Check className="ml-auto size-3.5 shrink-0" aria-hidden="true" /> : null}
          </label>
        ))}
      </div>
    </fieldset>
  );
}

function PreferenceRange({
  icon,
  label,
  valueLabel,
  ariaLabel,
  min,
  max,
  value,
  onChange,
}: {
  readonly icon: ReactNode;
  readonly label: string;
  readonly valueLabel: string;
  readonly ariaLabel: string;
  readonly min: number;
  readonly max: number;
  readonly value: number;
  readonly onChange: (value: number) => void;
}) {
  const progress = ((value - min) / (max - min)) * 100;
  return (
    <label className="grid min-w-0 gap-3">
      <span className="flex items-center gap-2 text-xs font-medium text-[var(--foreground)]">
        <span className="text-[var(--muted-foreground)] [&>svg]:size-3.5" aria-hidden="true">{icon}</span>
        {label}
        <span className="ml-auto rounded-md bg-[var(--secondary)] px-2 py-0.5 text-[0.65rem] tabular-nums text-[var(--muted-foreground)]">{valueLabel}</span>
      </span>
      <input
        type="range"
        min={min}
        max={max}
        value={value}
        aria-label={ariaLabel}
        className="product-range"
        style={{ "--range-progress": `${progress}%` } as CSSProperties}
        onChange={(event) => onChange(Number(event.target.value))}
      />
    </label>
  );
}
