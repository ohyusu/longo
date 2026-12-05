import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import ts from "typescript";
import { describe, expect, it } from "vitest";
import {
  createProductI18n,
  governedEffectLabel,
  projectionCopy,
  productCopyCatalog,
  resolveProductLocale,
} from "@/product/i18n/product-i18n";
import { approvalDecisionReason } from "@/product/approval/approval-presentation";

describe("product language", () => {
  it("resolves system, Chinese, and English preferences deterministically", () => {
    expect(resolveProductLocale("", "zh-Hans-CN")).toBe("zh-CN");
    expect(resolveProductLocale("en-US", "zh-CN")).toBe("en-US");
    expect(resolveProductLocale("zh-CN", "en-US")).toBe("zh-CN");
  });

  it("renders stable product facts in the selected language", () => {
    const english = createProductI18n("en-US");
    expect(english.t("timeline.filesKnown", {
      count: 2,
      additions: 8,
      deletions: 3,
    })).toBe("2 files · +8 −3");
    expect(english.t("timeline.searches", { count: 1 })).toBe("1 search");
    expect(english.t("timeline.operations", { count: 1 })).toBe("1 operation");
    expect(english.t("unit.bytes", { count: 1 })).toBe("1 byte");
    expect(governedEffectLabel(english, "WORKSPACE_WRITE · LOCAL_COMMAND"))
      .toBe("Project file change · Local command");
  });


  it.each(["zh-CN", "en-US"] as const)("preserves literal task names in %s confirmation copy", (locale) => {
    const title = "Repair $& $$ $` $' replacement handling";
    expect(createProductI18n(locale).t("session.delete.title", { title })).toBe(
      locale === "zh-CN" ? `删除“${title}”？` : `Delete “${title}”?`,
    );
  });

  it("keeps implementation architecture out of primary Chinese product copy", () => {
    const forbiddenChinese = /Java 主机|主机|App Protocol|Product Host|Runtime Session|Composer|\bAgent\b|本机 Java 服务|本机 Agent 服务/u;
    const forbiddenEnglish = /(?:local )?Java (?:Authority|Host|Runtime|service)|\bThe Host\b|Host-confirmed|App Protocol|Product Host|Runtime Session|Composer/u;
    expect(productCopyCatalog("zh-CN").filter((copy) => forbiddenChinese.test(copy)))
      .toEqual([]);
    expect(productCopyCatalog("en-US").filter((copy) => forbiddenEnglish.test(copy)))
      .toEqual([]);
  });

  it("keeps locale catalogs complete and prevents cross-language leakage", () => {
    const chinese = productCopyCatalog("zh-CN");
    const english = productCopyCatalog("en-US");
    expect(chinese).toHaveLength(english.length);
    expect(english.filter((copy) => /[\u3400-\u9fff]/u.test(copy))).toEqual([]);
    for (let index = 0; index < chinese.length; index++) {
      const placeholders = (value: string) => [...value.matchAll(/\{([a-zA-Z][a-zA-Z0-9]*)\}/gu)]
        .map((match) => match[1]).sort();
      expect(placeholders(chinese[index]!)).toEqual(placeholders(english[index]!));
    }
  });

  it("localizes projection copy references and preserves unknown factual fallback", () => {
    const chinese = createProductI18n("zh-CN");
    const english = createProductI18n("en-US");
    const copy = { key: "timeline.tool.applyPatch" } as const;
    expect(projectionCopy(chinese, copy, "apply_patch")).toBe("应用变更");
    expect(projectionCopy(english, copy, "apply_patch")).toBe("Apply changes");
    expect(projectionCopy(chinese, { key: "timeline.tool.writeFile" }, "write_file"))
      .toBe("写入文件");
    expect(projectionCopy(english, { key: "future.copy" }, "raw-fact"))
      .toBe("raw-fact");
  });

  it("localizes product-generated approval receipts without rewriting human feedback", () => {
    const chinese = createProductI18n("zh-CN");
    const english = createProductI18n("en-US");
    expect(approvalDecisionReason("Approved once in Longo Code", chinese))
      .toBe("用户在 Longo Code 中仅允许本次操作");
    expect(approvalDecisionReason("用户在 Longo Code 中拒绝了此操作", english))
      .toBe("Denied by the user in Longo Code");
    expect(approvalDecisionReason("Please use the read-only command instead", chinese))
      .toBe("Please use the read-only command instead");
  });

  it("keeps literal product copy out of rendered TSX", () => {
    const sourceRoot = join(process.cwd(), "src");
    const offenders: string[] = [];
    for (const file of sourceFiles(sourceRoot)) {
      const source = ts.createSourceFile(
        file,
        readFileSync(file, "utf8"),
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TSX,
      );
      offenders.push(...literalProductCopyOffenders(
        source,
        file.slice(sourceRoot.length + 1),
      ));
    }
    expect(offenders).toEqual([]);
  });

  it("audits conditional, template, and expression-attribute product copy", () => {
    const source = ts.createSourceFile(
      "fixture.tsx",
      [
        "const View = ({ chinese }: { chinese: boolean }) => (",
        "  <div title={chinese ? '详情' : 'Details'}>",
        "    {chinese ? `已完成 ${1} 项` : `Completed ${1} items`}",
        "  </div>",
        ");",
      ].join("\n"),
      ts.ScriptTarget.Latest,
      true,
      ts.ScriptKind.TSX,
    );

    expect(literalProductCopyOffenders(source, "fixture.tsx")).toEqual([
      "fixture.tsx:2 详情",
      "fixture.tsx:2 Details",
      "fixture.tsx:3 已完成 ${…} 项",
      "fixture.tsx:3 Completed ${…} items",
    ]);
  });
});

const allowedProductLiterals = new Set(["English", "简体中文", "SHA-256"]);
const userFacingAttributes = new Set([
  "aria-label",
  "alt",
  "cancelLabel",
  "confirmLabel",
  "description",
  "emptyDescription",
  "emptyTitle",
  "heading",
  "helperText",
  "hint",
  "label",
  "placeholder",
  "searchPlaceholder",
  "title",
  "tooltip",
]);

function literalProductCopyOffenders(source: ts.SourceFile, file: string): string[] {
  const offenders: string[] = [];
  const record = (node: ts.Node, value: string) => {
    const copy = value.replace(/\s+/gu, " ").trim();
    if (copy.length === 0 || allowedProductLiterals.has(copy) || !/\p{L}/u.test(copy)) return;
    const position = source.getLineAndCharacterOfPosition(node.getStart(source));
    offenders.push(`${file}:${position.line + 1} ${copy}`);
  };
  const recordRenderedExpression = (expression: ts.Expression | undefined): void => {
    if (expression === undefined) return;
    if (ts.isStringLiteral(expression) || ts.isNoSubstitutionTemplateLiteral(expression)) {
      record(expression, expression.text);
      return;
    }
    if (ts.isTemplateExpression(expression)) {
      const visible = [expression.head.text, ...expression.templateSpans.map((span) => (
        `\${…}${span.literal.text}`
      ))].join("");
      record(expression, visible);
      return;
    }
    if (ts.isConditionalExpression(expression)) {
      recordRenderedExpression(expression.whenTrue);
      recordRenderedExpression(expression.whenFalse);
      return;
    }
    if (ts.isParenthesizedExpression(expression)
      || ts.isAsExpression(expression)
      || ts.isNonNullExpression(expression)) {
      recordRenderedExpression(expression.expression);
      return;
    }
    if (ts.isBinaryExpression(expression)) {
      const operator = expression.operatorToken.kind;
      if (operator === ts.SyntaxKind.PlusToken) {
        recordRenderedExpression(expression.left);
        recordRenderedExpression(expression.right);
      } else if (operator === ts.SyntaxKind.AmpersandAmpersandToken
        || operator === ts.SyntaxKind.BarBarToken
        || operator === ts.SyntaxKind.QuestionQuestionToken) {
        recordRenderedExpression(expression.right);
      }
    }
  };
  const visit = (node: ts.Node) => {
    if (ts.isJsxText(node)) record(node, node.getText(source));
    if (ts.isJsxAttribute(node) && node.initializer !== undefined
      && ts.isStringLiteral(node.initializer)
      && userFacingAttributes.has(node.name.getText(source))) {
      record(node, node.initializer.text);
    }
    if (ts.isJsxAttribute(node) && node.initializer !== undefined
      && ts.isJsxExpression(node.initializer)
      && userFacingAttributes.has(node.name.getText(source))) {
      recordRenderedExpression(node.initializer.expression);
    }
    if (ts.isJsxExpression(node) && !ts.isJsxAttribute(node.parent)) {
      recordRenderedExpression(node.expression);
    }
    ts.forEachChild(node, visit);
  };
  visit(source);
  return offenders;
}

function sourceFiles(root: string): string[] {
  return readdirSync(root, { withFileTypes: true }).flatMap((entry) => {
    const path = join(root, entry.name);
    if (entry.isDirectory()) return sourceFiles(path);
    return entry.isFile() && path.endsWith(".tsx") ? [path] : [];
  });
}
