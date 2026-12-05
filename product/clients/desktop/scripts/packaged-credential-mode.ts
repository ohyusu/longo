import * as ts from "typescript";

export function compiledCredentialMode(main: string): "release" | "local-directory" | undefined {
  const source = ts.createSourceFile("main.js", main, ts.ScriptTarget.Latest, false, ts.ScriptKind.JS);
  const factories = source.statements.filter((node): node is ts.FunctionDeclaration =>
    ts.isFunctionDeclaration(node) && node.name?.text === "desktopCredentialStore");
  const body = factories.length === 1 ? factories[0]?.body : undefined;
  if (body?.statements.length !== 2) return undefined;

  // Inspect the two bound operations without evaluating packaged JavaScript.
  // Bun assigns numeric suffixes to imported path helpers when bundling.
  const [setup, create] = body.statements;
  if (!setup || !create || !ts.isVariableStatement(setup) || !ts.isReturnStatement(create)) return undefined;
  const printer = ts.createPrinter({ removeComments: true });
  const print = (node: ts.Node) => printer.printNode(ts.EmitHint.Unspecified, node, source).trim();
  const file = /^const file = join\d*\(app\.getPath\("userData"\), credentialFileName\(provider, baseUrl, (true|false)\)\);$/u.exec(print(setup));
  const returned = print(create);
  if (file?.[1] === "false" && returned === "return new SecureDesktopCredentialStore(file, safeStorage, process.platform);") {
    return "release";
  }
  if (file?.[1] === "true" && returned === "return new OwnerPrivateDesktopCredentialStore(file);") {
    return "local-directory";
  }
  return undefined;
}
