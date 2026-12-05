import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  nativeCopy,
  nativeCopyCatalog,
  resolveNativeLocale,
} from "../main/native-copy.js";

describe("Desktop native product language", () => {
  test("selects Chinese only for Chinese system locales", () => {
    assert.equal(resolveNativeLocale("zh-CN"), "zh-CN");
    assert.equal(resolveNativeLocale("zh-Hant-TW"), "zh-CN");
    assert.equal(resolveNativeLocale("en-US"), "en-US");
    assert.equal(resolveNativeLocale("ja-JP"), "en-US");
  });

  test("keeps the English catalog free of mixed Chinese copy", () => {
    assert.equal(nativeCopyCatalog("en-US").some((copy) => /[\u3400-\u9fff]/u.test(copy)), false);
    assert.equal(nativeCopy("en-US", "openProject"), "Open project");
    assert.equal(nativeCopy("zh-CN", "openProject"), "打开项目");
  });
});
