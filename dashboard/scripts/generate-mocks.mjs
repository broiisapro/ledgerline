#!/usr/bin/env node
/**
 * Produces the dashboard's MSW handlers, the currency exponent table and the enum value lists
 * from the committed OpenAPI contract. The outputs are committed; regenerate them with
 * `pnpm -C dashboard mocks:generate` (or `pnpm openapi:types` for the typed schema at the root).
 */
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { parse } from "yaml";

const scriptDir = dirname(fileURLToPath(import.meta.url));
const dashboardDir = resolve(scriptDir, "..");
const repoRoot = resolve(dashboardDir, "..");
const specPath = join(repoRoot, "openapi", "ledgerline.yaml");
const spec = parse(readFileSync(specPath, "utf8"));

const HTTP_METHODS = ["get", "post", "put", "patch", "delete"];
const BANNER = `/*
 * Produced by dashboard/scripts/generate-mocks.mjs from openapi/ledgerline.yaml.
 * Regenerate with: pnpm -C dashboard mocks:generate
 * Do not edit by hand.
 */`;

function toMswPath(openApiPath) {
  return openApiPath.replace(/\{([^}]+)\}/g, ":$1");
}

function primarySuccessResponse(operation) {
  const entry = Object.entries(operation.responses).find(([status]) => /^2\d\d$/.test(status));
  if (entry === undefined) {
    throw new Error(`${operation.operationId} has no success response`);
  }
  const [status, response] = entry;
  const media = response.content === undefined ? undefined : Object.entries(response.content)[0];
  return { status, media };
}

function mediaExample(media) {
  if (media === undefined) {
    return undefined;
  }
  const [, definition] = media;
  if (definition.examples !== undefined) {
    const first = Object.values(definition.examples)[0];
    return first.value;
  }
  if (definition.example !== undefined) {
    return definition.example;
  }
  throw new Error("success response has no example");
}

/** Collect every operation with its id, method, MSW path and primary success example. */
const operations = [];
for (const [path, item] of Object.entries(spec.paths)) {
  for (const method of HTTP_METHODS) {
    const operation = item[method];
    if (operation === undefined) {
      continue;
    }
    const { status, media } = primarySuccessResponse(operation);
    operations.push({
      operationId: operation.operationId,
      method,
      path,
      mswPath: toMswPath(path),
      status: Number(status),
      mediaType: media === undefined ? undefined : media[0],
      example: mediaExample(media),
    });
  }
}

const duplicated = operations.map((op) => op.operationId).filter((id, index, all) => all.indexOf(id) !== index);
if (duplicated.length > 0) {
  throw new Error(`duplicate operationIds: ${duplicated.join(", ")}`);
}

const examplesSource = `export const specExamples: Record<string, unknown> = ${JSON.stringify(
  Object.fromEntries(
    operations.filter((op) => op.example !== undefined).map((op) => [op.operationId, op.example]),
  ),
  null,
  2,
)};`;

const handlerSource = operations
  .map((op) => {
    if (op.example === undefined) {
      return `  http.${op.method}("${op.mswPath}", () => new HttpResponse(null, { status: ${op.status} })),`;
    }
    if (op.mediaType === "application/json") {
      return `  http.${op.method}("${op.mswPath}", () => json(specExamples.${op.operationId})),`;
    }
    return `  http.${op.method}("${op.mswPath}", () =>
    new HttpResponse(String(specExamples.${op.operationId}), { status: ${op.status}, headers: { "content-type": "${op.mediaType}" } }),
  ),`;
  })
  .join("\n");

const handlersFile = `${BANNER}
import { http, HttpResponse, type HttpHandler } from "msw";

/**
 * The primary success-response example of every operation in the contract, keyed by operationId.
 * \`mocks/handlers.ts\` reuses these values for the few endpoints that need behaviour beyond a
 * static example (the session cookie flow and the cursor-paginated payments list).
 */
${examplesSource}

function json(value: unknown) {
  return HttpResponse.json(value as Record<string, unknown>);
}

/**
 * One handler per operation, answering with the contract's own example. Hand-written handlers
 * registered before these take precedence; anything unmocked falls through to the network.
 */
export const specHandlers: HttpHandler[] = [
${handlerSource}
];
`;

const exponentsFile = `${BANNER}
/**
 * Minor-unit exponent per currency, read from the contract's root \`x-currency-exponents\`
 * extension. Never assume two decimals: JPY has none.
 */
export const CURRENCY_EXPONENTS: Record<string, number> = ${JSON.stringify(
  spec["x-currency-exponents"],
  null,
  2,
)};
`;

const stringEnums = Object.entries(spec.components.schemas).filter(
  ([, schema]) => Array.isArray(schema.enum) && schema.enum.every((value) => typeof value === "string"),
);
const enumSource = stringEnums
  .map(
    ([name, schema]) =>
      `export const ${name}Values = [\n${schema.enum.map((value) => `  "${value}",`).join("\n")}\n] as const;`,
  )
  .join("\n\n");

const enumsFile = `${BANNER}
/**
 * The contract's string enum values, for selects and filters. The corresponding TypeScript types
 * live in schema.d.ts, which is produced by \`pnpm openapi:types\`.
 */
${enumSource}
`;

mkdirSync(join(dashboardDir, "src", "mocks"), { recursive: true });
mkdirSync(join(dashboardDir, "src", "api"), { recursive: true });
writeFileSync(join(dashboardDir, "src", "mocks", "handlers.generated.ts"), handlersFile);
writeFileSync(join(dashboardDir, "src", "api", "currency-exponents.generated.ts"), exponentsFile);
writeFileSync(join(dashboardDir, "src", "api", "enums.generated.ts"), enumsFile);
console.log(
  `wrote ${operations.length} handlers, ${stringEnums.length} enums and the exponent table from openapi/ledgerline.yaml`,
);
