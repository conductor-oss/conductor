/**
 * Query model for the workflow execution search.
 *
 * The Filters and Query modes share one state. Filters mode edits the
 * structured fields; Query mode edits the same fields as query text. These
 * helpers move state between the two representations without losing anything:
 *
 *  - `filtersToQueryText` folds the structured filters into query text when the
 *    user switches to Query mode.
 *  - `parseQueryText` pulls the clauses Filters mode can represent back out of
 *    the query text when the user switches to Filters mode, and keeps whatever
 *    it cannot represent as a `remainder` that stays applied.
 *
 * Values are sent unquoted in `IN (...)` lists (`workflowType IN (a,b)`,
 * `workflowId IN (x)`): some index backends strip quotes from `field='x'` and
 * others match them literally, so a quoted value finds nothing on those.
 * `IN` with bare values matches on every backend.
 */

export interface StructuredFilters {
  workflowType: string[];
  workflowId: string;
  correlationIds: string[];
  idempotencyKey: string[];
  excludeSubExecutions: boolean;
  status: string[];
}

export const EMPTY_FILTERS: StructuredFilters = {
  workflowType: [],
  workflowId: "",
  correlationIds: [],
  idempotencyKey: [],
  excludeSubExecutions: false,
  status: [],
};

export interface ParsedQuery {
  /** Filters recovered from the query text. Absent keys were not mentioned. */
  filters: Partial<StructuredFilters>;
  /** Clauses Filters mode cannot represent, joined with AND. */
  remainder: string;
}

const AND = /\s+AND\s+/gi;
const HAS_OR = /\s+OR\s+/i;

/**
 * Blanks out the inside of quoted values, keeping every character position,
 * so keyword and parenthesis checks only ever see the query's own syntax.
 */
const maskQuoted = (text: string): string =>
  text.replace(
    /(['"])(.*?)\1/g,
    (_m, q: string, body: string) => `${q}${"_".repeat(body.length)}${q}`,
  );

/** Splits an `IN (...)` list or a single value into clean strings. */
const splitValues = (raw: string): string[] =>
  raw
    .split(",")
    .map((v) => v.trim().replace(/^['"]|['"]$/g, ""))
    .filter((v) => v.length > 0);

const listClause = (field: string, values: string[]) =>
  `${field} IN (${values.join(",")})`;

/**
 * Builds the clauses for the structured filters, in the order the search has
 * always sent them. Status is included only when `includeStatus` is set.
 */
export const structuredClauses = (
  filters: StructuredFilters,
  { includeStatus }: { includeStatus: boolean },
): string[] => {
  const clauses: string[] = [];
  if (filters.workflowType.length > 0) {
    clauses.push(listClause("workflowType", filters.workflowType));
  }
  if (filters.workflowId) {
    clauses.push(listClause("workflowId", [filters.workflowId]));
  }
  if (includeStatus && filters.status.length > 0) {
    clauses.push(listClause("status", filters.status));
  }
  if (filters.correlationIds.length > 0) {
    clauses.push(listClause("correlationId", filters.correlationIds));
  }
  if (filters.idempotencyKey.length > 0) {
    clauses.push(listClause("idempotencyKey", filters.idempotencyKey));
  }
  if (filters.excludeSubExecutions) {
    clauses.push(`parentWorkflowId=""`);
  }
  return clauses;
};

/**
 * Query text for entering Query mode: the structured filters (status stays on
 * the shared status strip) followed by any clauses already kept as remainder.
 */
export const filtersToQueryText = (
  filters: StructuredFilters,
  remainder: string,
): string =>
  [...structuredClauses(filters, { includeStatus: false }), remainder.trim()]
    .filter((c) => c.length > 0)
    .join(" AND ");

const RECOGNIZERS: {
  pattern: RegExp;
  apply: (match: RegExpMatchArray, into: Partial<StructuredFilters>) => void;
}[] = [
  {
    pattern: /^workflowType\s+IN\s*\((.*)\)$/i,
    apply: (m, into) => {
      into.workflowType = [...(into.workflowType ?? []), ...splitValues(m[1])];
    },
  },
  {
    pattern: /^workflowType\s*=\s*(['"]?)([^'"]+)\1$/i,
    apply: (m, into) => {
      into.workflowType = [...(into.workflowType ?? []), m[2].trim()];
    },
  },
  {
    pattern: /^workflowId\s*=\s*(['"]?)([^'"]+)\1$/i,
    apply: (m, into) => {
      into.workflowId = m[2].trim();
    },
  },
  {
    // Filters mode holds one workflow ID, so only a one-value list maps back.
    pattern: /^workflowId\s+IN\s*\(\s*(['"]?)([^,'"()]+)\1\s*\)$/i,
    apply: (m, into) => {
      into.workflowId = m[2].trim();
    },
  },
  {
    pattern: /^status\s+IN\s*\((.*)\)$/i,
    apply: (m, into) => {
      into.status = [...(into.status ?? []), ...splitValues(m[1])];
    },
  },
  {
    pattern: /^status\s*=\s*(['"]?)([A-Z_]+)\1$/i,
    apply: (m, into) => {
      into.status = [...(into.status ?? []), m[2].toUpperCase()];
    },
  },
  {
    pattern: /^correlationId\s+IN\s*\((.*)\)$/i,
    apply: (m, into) => {
      into.correlationIds = [
        ...(into.correlationIds ?? []),
        ...splitValues(m[1]),
      ];
    },
  },
  {
    pattern: /^correlationId\s*=\s*(['"]?)([^'"]+)\1$/i,
    apply: (m, into) => {
      into.correlationIds = [...(into.correlationIds ?? []), m[2].trim()];
    },
  },
  {
    pattern: /^idempotencyKey\s+IN\s*\((.*)\)$/i,
    apply: (m, into) => {
      into.idempotencyKey = [
        ...(into.idempotencyKey ?? []),
        ...splitValues(m[1]),
      ];
    },
  },
  {
    pattern: /^idempotencyKey\s*=\s*(['"]?)([^'"]+)\1$/i,
    apply: (m, into) => {
      into.idempotencyKey = [...(into.idempotencyKey ?? []), m[2].trim()];
    },
  },
  {
    pattern: /^parentWorkflowId\s*=\s*(""|'')$/i,
    apply: (_m, into) => {
      into.excludeSubExecutions = true;
    },
  },
];

/**
 * Recovers the structured filters from query text. Anything with OR, grouping
 * parentheses, or a clause Filters mode has no control for stays in the
 * remainder, untouched, so switching modes never changes the results.
 */
export const parseQueryText = (text: string): ParsedQuery => {
  const trimmed = text.trim();
  if (!trimmed) {
    return { filters: {}, remainder: "" };
  }

  // Grouping or OR changes the meaning of every clause around it, so the whole
  // query stays as written. IN lists are the only parentheses we can split on.
  const masked = maskQuoted(trimmed);
  const withoutInLists = masked.replace(/\bIN\s*\([^()]*\)/gi, "IN_LIST");
  if (HAS_OR.test(masked) || /[()]/.test(withoutInLists)) {
    return { filters: {}, remainder: trimmed };
  }

  // Split on AND found in the masked text, then slice the original, so an AND
  // inside a quoted value never splits a clause.
  const clauses: string[] = [];
  let start = 0;
  for (const match of masked.matchAll(AND)) {
    clauses.push(trimmed.slice(start, match.index));
    start = (match.index ?? 0) + match[0].length;
  }
  clauses.push(trimmed.slice(start));

  const filters: Partial<StructuredFilters> = {};
  const kept: string[] = [];

  clauses.forEach((rawClause) => {
    const clause = rawClause.trim();
    if (!clause) return;
    const recognizer = RECOGNIZERS.find(({ pattern }) => pattern.test(clause));
    if (recognizer) {
      recognizer.apply(clause.match(recognizer.pattern)!, filters);
    } else {
      kept.push(clause);
    }
  });

  return { filters, remainder: kept.join(" AND ") };
};

/**
 * True when the query text constrains `field` itself, e.g. `status` or
 * `startTime`. Quoted values and dotted paths such as `output.status` or
 * `input.startTime` do not count, since they leave the control's own field
 * unconstrained.
 */
export const queryMentions = (text: string, field: string): boolean =>
  new RegExp(`(^|[^.\\w])${field}(?![.\\w])`, "i").test(maskQuoted(text));

/**
 * Neither index backend can escape a value. Elasticsearch splits `IN (...)`
 * lists on every comma and stops at the first `)`; the SQL-backed indexes drop
 * every quote and parenthesis, split lists on commas and split the query on
 * " AND ". A value containing any of these cannot be matched exactly, so it is
 * refused with this reason rather than sent as a broken clause.
 */
export const unsearchableReason = (value: string): string | null =>
  /[,()'"]/.test(value) || /\s(and|or)\s/i.test(value)
    ? "Search can't match values that contain commas, quotes, parentheses or the words AND / OR."
    : null;

/**
 * Old links and hand-written URLs can carry `a,b` in one list param. Commas
 * can never be part of a searchable value, so they always mean separate
 * values; splitting them gives one removable chip per value.
 */
export const splitListParam = (values: string[]): string[] => [
  ...new Set(values.flatMap(splitValues)),
];
