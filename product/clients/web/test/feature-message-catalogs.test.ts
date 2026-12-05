import { expect, test } from "vitest";
import { sessionAuthorityMessagesZh } from "@/product/i18n/session-authority-messages-zh";
import { sessionAuthorityMessagesEn } from "@/product/i18n/session-authority-messages-en";
import { settingsSurfaceMessagesZh } from "@/product/i18n/settings-surface-messages-zh";
import { settingsSurfaceMessagesEn } from "@/product/i18n/settings-surface-messages-en";

test.each([
  ["Session authority", sessionAuthorityMessagesZh, sessionAuthorityMessagesEn],
  ["deferred Settings", settingsSurfaceMessagesZh, settingsSurfaceMessagesEn],
])("%s retains every key and placeholder in both languages", (_name, chinese, english) => {
  expect(Object.keys(chinese)).toEqual(Object.keys(english));
  const placeholders = (value: string) => [...value.matchAll(/\{([a-zA-Z][a-zA-Z0-9]*)\}/gu)].map(match => match[1]).sort();
  for (const [key, value] of Object.entries(chinese)) {
    const translated = (english as Record<string, string>)[key]!;
    expect(placeholders(value)).toEqual(placeholders(translated));
    expect(translated).not.toMatch(/[\u3400-\u9fff]/u);
  }
});
