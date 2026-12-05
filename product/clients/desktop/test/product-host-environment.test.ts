import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { productHostEnvironment } from "../main/product-host-environment.js";

describe("Java Product Host environment", () => {
  test("projects the Java-owned DeepSeek configuration and isolates Desktop state", () => {
    const environment = productHostEnvironment(
      { PATH: "/bin" },
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "max",
        credentialConfigured: true,
      },
      { DEEPSEEK_API_KEY: "fixture-secret" },
      "/Users/test/Library/Application Support/Longo Code",
      "/workspace",
      "deepseek",
    );

    assert.equal(environment.LONGO_PROVIDER, "deepseek");
    assert.equal(environment.LONGO_MODEL, "deepseek-v4-flash");
    assert.equal(environment.LONGO_DEEPSEEK_REASONING_EFFORT, "max");
    assert.equal(environment.DEEPSEEK_API_KEY, "fixture-secret");
    assert.equal(
      environment.LONGO_SESSION_DIRECTORY,
      "/Users/test/Library/Application Support/Longo Code/product-state-v2/sessions",
    );
    assert.equal(
      environment.LONGO_PRODUCT_STATE_FILE,
      "/Users/test/Library/Application Support/Longo Code/product-state-v2/ui-v2.json",
    );
    assert.equal(environment.LONGO_WORKSPACE, "/workspace");
  });

  test("retains explicit disposable state roots used by smoke and CI", () => {
    const environment = productHostEnvironment(
      {
        LONGO_SESSION_DIRECTORY: "/tmp/sessions",
        LONGO_PRODUCT_STATE_FILE: "/tmp/state/ui.json",
      },
      {
        provider: "openai",
        model: "gpt-5.6-sol",
        reasoningEffort: "",
        credentialConfigured: true,
      },
      { OPENAI_API_KEY: "fixture-secret" },
      "/user-data",
      "/workspace",
      "deepseek,openai",
    );

    assert.equal(environment.LONGO_SESSION_DIRECTORY, "/tmp/sessions");
    assert.equal(environment.LONGO_PRODUCT_STATE_FILE, "/tmp/state/ui.json");
    assert.equal(environment.LONGO_PROVIDER, "openai");
    assert.equal(environment.LONGO_MODEL, "gpt-5.6-sol");
    assert.equal(environment.LONGO_DEEPSEEK_REASONING_EFFORT, undefined);
  });

  test("admits only an explicit loopback Provider endpoint during Desktop smoke", () => {
    const environment = productHostEnvironment(
      {
        LONGO_DESKTOP_SMOKE: "active-run-crash",
        LONGO_BASE_URL: "http://127.0.0.1:43127/v1/",
      },
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "high",
        credentialConfigured: true,
      },
      { DEEPSEEK_API_KEY: "fixture-secret" },
      "/user-data",
      "/workspace",
      "deepseek",
    );

    assert.equal(environment.LONGO_BASE_URL, "http://127.0.0.1:43127/v1/");
    assert.equal(productHostEnvironment(
      { LONGO_BASE_URL: "http://127.0.0.1:43127/v1/" },
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "high",
        credentialConfigured: true,
      },
      { DEEPSEEK_API_KEY: "fixture-secret" },
      "/user-data",
      "/workspace",
      "deepseek",
    ).LONGO_BASE_URL, undefined);
  });

  test("scopes a compatible credential and Base URL away from official OpenAI", () => {
    const environment = productHostEnvironment(
      { OPENAI_API_KEY: "must-not-cross" },
      {
        provider: "openai-compatible",
        model: "gpt-5.6-sol",
        reasoningEffort: "",
        credentialConfigured: true,
        baseUrl: "https://gateway.example/v1",
      },
      { OPENAI_COMPATIBLE_API_KEY: "compatible-secret" },
      "/user-data",
      "/workspace",
      "openai,openai-compatible",
    );

    assert.equal(environment.LONGO_PROVIDER, "openai-compatible");
    assert.equal(environment.LONGO_BASE_URL, "https://gateway.example/v1");
    assert.equal(environment.OPENAI_COMPATIBLE_API_KEY, "compatible-secret");
    assert.equal(environment.OPENAI_API_KEY, undefined);
  });

  test("publishes every configured bundled Provider without accepting arbitrary secrets", () => {
    const environment = productHostEnvironment(
      { OPENAI_API_KEY: "inherited-secret" },
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "auto",
        credentialConfigured: true,
      },
      { DEEPSEEK_API_KEY: "deepseek-secret", OPENAI_API_KEY: "openai-secret" },
      "/user-data",
      "/workspace",
      "deepseek,openai",
    );

    assert.equal(environment.DEEPSEEK_API_KEY, "deepseek-secret");
    assert.equal(environment.OPENAI_API_KEY, "openai-secret");
    assert.throws(() => productHostEnvironment(
      {},
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "auto",
        credentialConfigured: true,
      },
      { DEEPSEEK_API_KEY: "deepseek-secret", ANTHROPIC_API_KEY: "not-bundled" },
      "/user-data",
      "/workspace",
      "deepseek,openai",
    ), /only non-empty bundled Provider credentials/);
  });

  test("launches the workbench without a credential while keeping Provider calls closed", () => {
    const environment = productHostEnvironment(
      {
        DEEPSEEK_API_KEY: "stale-secret",
        OPENAI_API_KEY: "stale-openai",
        ZHIPU_API_KEY: "stale-zhipu",
        ANTHROPIC_API_KEY: "stale-anthropic",
      },
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "max",
        credentialConfigured: false,
      },
      {},
      "/user-data",
      "/workspace",
      "deepseek",
    );

    assert.equal(environment.LONGO_CREDENTIAL_STATE, "missing-v1");
    assert.equal(environment.DEEPSEEK_API_KEY, undefined);
    assert.equal(environment.OPENAI_API_KEY, undefined);
    assert.equal(environment.ZHIPU_API_KEY, undefined);
    assert.equal(environment.ANTHROPIC_API_KEY, undefined);
    assert.equal(environment.LONGO_DESKTOP_LAUNCH, "1");
  });

  test("keeps configured alternatives available when the active Provider has no credential", () => {
    const environment = productHostEnvironment(
      {},
      {
        provider: "deepseek",
        model: "deepseek-v4-flash",
        reasoningEffort: "auto",
        credentialConfigured: false,
      },
      { OPENAI_API_KEY: "openai-secret" },
      "/user-data",
      "/workspace",
      "deepseek,openai",
    );

    assert.equal(environment.LONGO_CREDENTIAL_STATE, "missing-v1");
    assert.equal(environment.DEEPSEEK_API_KEY, undefined);
    assert.equal(environment.OPENAI_API_KEY, "openai-secret");
  });
});
