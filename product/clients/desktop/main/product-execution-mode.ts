import { readFileSync } from "node:fs";
import { join } from "node:path";
import {
  productExecutionMode,
  productHostClass,
  PRODUCT_STATUS_HOST_CLASS,
  requirePackagedExecutionMode,
} from "../../../../scripts/product-execution-mode.js";

/** Selects only a Host physically included in the signed product resources. */
export function bundledProductHostArguments(
  resourcesRoot: string,
  environment: NodeJS.ProcessEnv,
): readonly string[] {
  const mode = productExecutionMode(environment.LONGO_EXECUTION_MODE);
  requirePackagedExecutionMode(mode, readFileSync(join(resourcesRoot, "product/EXECUTION_MODES"), "utf8"));
  return [
    `-Dlongo.appserver.host=${productHostClass(mode)}`,
    `-Dlongo.appserver.statusHost=${PRODUCT_STATUS_HOST_CLASS}`,
  ];
}
