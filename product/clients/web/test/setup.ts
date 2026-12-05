import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";
import { loadProductI18n } from "@/product/i18n/product-i18n";

// Unit tests exercise both product languages synchronously. Production loads
// only the active locale; the shared test setup makes both deterministic
// without pulling the English catalog into the production entry graph.
await loadProductI18n("en-US");

afterEach(cleanup);
