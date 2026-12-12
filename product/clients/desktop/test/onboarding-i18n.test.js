import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, test } from "node:test";
import { isProductConfigurationInput } from "../main/product-configuration.js";
import {
  DEEPSEEK_REASONING_EFFORTS,
  DEEPSEEK_PRODUCT_MODELS,
  OPENAI_PRODUCT_MODELS,
  PRODUCT_PROVIDERS,
  ZHIPU_PRODUCT_MODELS,
} from "../../typescript/src/platform.ts";
import {
  onboardingCopy,
  onboardingCopyCatalog,
  onboardingProfileSummary,
  onboardingReason,
  resolveOnboardingLocale,
} from "../onboarding/i18n.js";

describe("Desktop onboarding product language", () => {
  test("selects a complete product locale from the system locale", () => {
    assert.equal(resolveOnboardingLocale("zh-Hant-TW"), "zh-CN");
    assert.equal(resolveOnboardingLocale("en-GB"), "en-US");
  });

  test("keeps the English catalog free of mixed Chinese copy", () => {
    const targetLanguageLabel = onboardingCopy("en-US", "switchLabel");
    assert.equal(
      onboardingCopyCatalog("en-US")
        .filter((copy) => copy !== targetLanguageLabel)
        .some((copy) => /[\u3400-\u9fff]/u.test(copy)),
      false,
    );
    assert.equal(onboardingCopy("zh-CN", "save"), "保存并启动");
    assert.equal(onboardingCopy("en-US", "save"), "Save and start");
  });

  test("explains planning and coding support before Windows users enter a provider key", () => {
    assert.match(onboardingCopy("en-US", "introWindows"), /Plan mode.*default approval policy.*macOS or Linux/u);
    assert.match(onboardingCopy("zh-CN", "introWindows"), /规划模式.*默认审批策略.*macOS 或 Linux/u);
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    assert.ok(html.indexOf('id="setup-intro"') >= 0 && html.indexOf('id="setup-intro"') < html.indexOf('id="api-key"'));
  });

  test("keeps implementation architecture out of first-run product copy", () => {
    const forbiddenChinese = /Java 主机|本机 Java 服务|Product Host|Runtime Session|App Protocol|WebSocket/u;
    const forbiddenEnglish = /(?:local )?Java (?:Authority|Host|Runtime|service)|Product Host|Runtime Session|App Protocol|WebSocket/u;
    assert.deepEqual(
      onboardingCopyCatalog("zh-CN").filter((copy) => forbiddenChinese.test(copy)),
      [],
    );
    assert.deepEqual(
      onboardingCopyCatalog("en-US").filter((copy) => forbiddenEnglish.test(copy)),
      [],
    );
  });

  test("localizes stable Host reason codes without hiding unknown evidence", () => {
    assert.match(onboardingReason("zh-CN", "desktop.credentialMissing"), /模型服务/u);
    assert.match(onboardingReason("en-US", "desktop.credentialMissing"), /provider/u);
    assert.match(onboardingReason("zh-CN", "desktop.providerUnauthenticated"), /拒绝/u);
    assert.match(onboardingReason("en-US", "desktop.providerModelUnavailable"), /selected model/u);
    assert.equal(
      onboardingReason("en-US", "desktop.futureReason"),
      "The local configuration action did not complete. (desktop.futureReason)",
    );
  });

  test("offers every product-authorized DeepSeek model in the secure setup form", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    for (const model of DEEPSEEK_PRODUCT_MODELS) {
      assert.match(html, new RegExp(`value=["']${model}["']`, "u"));
    }
    for (const model of OPENAI_PRODUCT_MODELS) {
      assert.match(html, new RegExp(`value=["']${model}["']`, "u"));
    }
    for (const model of ZHIPU_PRODUCT_MODELS) {
      assert.match(html, new RegExp(`value=["']${model}["']`, "u"));
    }
    assert.match(html, /name=["']provider["'][^>]*value=["']openai["']/u);
    assert.match(html, /name=["']provider["'][^>]*value=["']zhipu["']/u);
  });

  test("keeps recommended models and manual entry aligned with the shared product capability catalog", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    assert.deepEqual(formValues(html, "provider"), [...PRODUCT_PROVIDERS]);
    assert.deepEqual(formValues(html, "model").toSorted(), [
      ...DEEPSEEK_PRODUCT_MODELS,
      ...OPENAI_PRODUCT_MODELS,
      ...ZHIPU_PRODUCT_MODELS,
      "__custom__",
    ].toSorted());
    assert.deepEqual(formValues(html, "effort"), [...DEEPSEEK_REASONING_EFFORTS]);
  });

  test("starts first-time users on the validated daily model profile", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    assert.deepEqual([...DEEPSEEK_PRODUCT_MODELS], ["deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash"]);
    assert.match(html, /name=["']model["'][^>]*value=["']deepseek-flash["'][^>]*checked/u);
    assert.match(html, /name=["']effort["'][^>]*value=["']auto["'][^>]*checked/u);
    assert.doesNotMatch(html, /value=["']deepseek-v4-pro["'][^>]*checked/u);
    assert.doesNotMatch(html, /value=["']max["'][^>]*checked/u);
    assert.ok(html.indexOf('value="deepseek-flash"') < html.indexOf('value="deepseek-v4-pro"'));
    assert.ok(html.indexOf('value="deepseek-v4-pro"') < html.indexOf('value="deepseek-v4-flash"'));
    assert.ok(html.indexOf('value="auto"') < html.indexOf('value="max"'));
    assert.equal(onboardingCopy("zh-CN", "modelFlashTag"), "推荐");
    assert.equal(onboardingCopy("en-US", "modelFlashTag"), "Recommended");
  });

  test("keeps the only blocking first-run decision ahead of optional tuning", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    assert.ok(html.indexOf('id="api-key"') < html.indexOf('class="advanced-settings"'));
    assert.match(html, /<details class=["']advanced-settings["']>/u);
    assert.doesNotMatch(html, /<details class=["']advanced-settings["'] open/u);
    assert.equal(onboardingCopy("zh-CN", "title"), "连接模型服务");
    assert.match(html, /id=["']advanced-settings-summary["']>DeepSeek V4\.1 Flash · 自动</u);
  });

  for (const model of ["constructor", "toString", "qwen3-coder"]) {
    test(`preserves exact supported model IDs in summaries: ${model}`, () => {
      assert.equal(isProductConfigurationInput({
        provider: "openai-compatible", model, reasoningEffort: "",
        baseUrl: "https://gateway.example.test/v1", apiKey: "synthetic-test-key",
      }), true);
      assert.equal(onboardingProfileSummary("en-US", model, ""), model);
      assert.equal(onboardingProfileSummary("zh-CN", model, ""), model);
    });
  }

  test("keeps the collapsed model summary synchronized with the selected profile", () => {
    const source = readFileSync(new URL("../onboarding/index.js", import.meta.url), "utf8");
    assert.equal(
      onboardingProfileSummary("zh-CN", "deepseek-flash", "max"),
      "DeepSeek V4.1 Flash · 最高",
    );
    assert.equal(onboardingProfileSummary("en-US", "gpt-5.6-terra", ""), "GPT-5.6 Terra");
    assert.match(source, /updateAdvancedSettingsSummary\(\);[\s\S]*renderStatus\(\);/u);
    assert.match(source, /\[\.\.\.modelChoices, \.\.\.effortChoices\][\s\S]*change/u);
  });

  test("does not accept configuration input before secure hydration settles", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    const source = readFileSync(new URL("../onboarding/index.js", import.meta.url), "utf8");
    assert.match(html, /<form id=["']setup-form["'] aria-busy=["']true["']/u);
    assert.match(html, /id=["']api-key["'][^>]*disabled/u);
    assert.match(html, /id=["']save["'][^>]*disabled/u);
    assert.match(html, /name=["']provider["'][^>]*value=["']deepseek["'][^>]*disabled/u);
    assert.match(html, /name=["']model["'][^>]*value=["']deepseek-flash["'][^>]*disabled/u);
    assert.match(html, /name=["']effort["'][^>]*value=["']high["'][^>]*disabled/u);
    assert.match(html, new RegExp(onboardingCopy("zh-CN", "loading"), "u"));
    assert.ok(source.indexOf("setConfigurationControlsDisabled(true)") < source.indexOf("bridge.load()"));
    assert.match(source, /if \(!result\.supported\)[\s\S]*?return;[\s\S]*?setConfigurationControlsDisabled\(false\)/u);
  });

  test("offers one explicit retry after secure hydration fails", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    const source = readFileSync(new URL("../onboarding/index.js", import.meta.url), "utf8");
    assert.match(html, /id=["']retry-load["'][^>]*data-i18n=["']retryLoad["'][^>]*hidden/u);
    assert.equal(onboardingCopy("zh-CN", "retryLoad"), "重新读取");
    assert.equal(onboardingCopy("en-US", "retryLoad"), "Retry");
    assert.match(source, /const hydrateConfiguration = async \(\) =>/u);
    assert.match(source, /if \(hydrationInFlight\) return;/u);
    assert.match(source, /if \(!result\.supported\)[\s\S]*?retryLoad\.hidden = false;[\s\S]*?return;/u);
    assert.match(source, /catch \{[\s\S]*?retryLoad\.hidden = false;/u);
    assert.match(source, /retryLoad\.addEventListener\("click", \(\) => void hydrateConfiguration\(\)\)/u);
  });

  test("hands unowned keyboard focus to the only actionable recovery or setup decision", () => {
    const source = readFileSync(new URL("../onboarding/index.js", import.meta.url), "utf8");
    assert.match(source, /const focusIfUnowned = \(target\) =>/u);
    assert.match(source, /pendingFocusTarget = target;\s*deliverPendingFocus\(\);/u);
    assert.match(source, /target\.focus\(\{ preventScroll: true \}\);/u);
    assert.match(source, /if \(document\.activeElement === target\) pendingFocusTarget = undefined;/u);
    assert.match(source, /window\.addEventListener\("focus", deliverPendingFocus\);/u);
    assert.match(source, /document\.addEventListener\("keydown", claimInput, \{ capture: true \}\);/u);
    assert.match(source, /document\.addEventListener\("pointerdown", claimInput, \{ capture: true \}\);/u);
    assert.match(source, /retryLoad\.hidden = false;\s*retryLoad\.disabled = false;\s*focusIfUnowned\(retryLoad\);/u);
    assert.match(source, /focusIfUnowned\(credentialConfigured \? save : apiKey\);/u);
    assert.doesNotMatch(source, /autofocus/u);
  });

  test("offers explicit offline continuation only after a transient connection result", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    const source = readFileSync(new URL("../onboarding/index.js", import.meta.url), "utf8");
    assert.match(html, /id="continue-offline"[^>]*hidden/u);
    assert.match(source, /desktop\.providerUnavailable/u);
    assert.match(source, /desktop\.providerUnreachable/u);
    assert.equal(onboardingCopy("zh-CN", "continueOffline"), "离线进入工作台");
    assert.equal(onboardingCopy("en-US", "continueOffline"), "Continue offline");
  });

  test("uses the restrained shared product language instead of a promotional visual treatment", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    const css = readFileSync(new URL("../onboarding/index.css", import.meta.url), "utf8");
    assert.match(html, /class=["']mark["'][^>]*>L</u);
    assert.match(css, /--brand:\s*#158050/u);
    assert.match(css, /@media\s*\(prefers-color-scheme:\s*dark\)/u);
    assert.doesNotMatch(css, /radial-gradient|backdrop-filter|#50c8da|#62cada/iu);
  });

  test("keeps the pre-script fallback honest on every supported desktop platform", () => {
    const html = readFileSync(new URL("../onboarding/index.html", import.meta.url), "utf8");
    assert.match(html, new RegExp(onboardingCopy("zh-CN", "privacy"), "u"));
    assert.match(html, new RegExp(onboardingCopy("zh-CN", "keyHelp"), "u"));
    assert.doesNotMatch(html, /macOS 系统凭据库/u);
  });
});

function formValues(html, name) {
  return [...html.matchAll(new RegExp(`<input\\b[^>]*\\bname=["']${name}["'][^>]*>`, "gu"))]
    .map(([input]) => input.match(/\bvalue=["']([^"']+)["']/u)?.[1])
    .filter((value) => value !== undefined);
}
