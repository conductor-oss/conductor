/*
 * Direction contract: workflow execution search (impeccable seed d6ae2091)
 * THESIS: Two front doors on one search. "Jump to run" serves people holding
 *   an ID; the status strip serves triage. Refuses the old model of two
 *   unrelated forms behind a "SQL format" switch.
 * OWN-WORLD: The Engineer's Workbench (DESIGN.md): flat Paper White on Canvas
 *   Gray, Lexend 13/300, Conductor Blue only for actions and focus, status
 *   pastels only for state, the Workbench Lift on contained buttons.
 * STORY: Paste an ID and land on the run, or press Failed and see what broke.
 *   Filters and Query are two views of the same state, so switching modes
 *   never changes the results.
 * FIRST VIEWPORT: the Filters / Query switch in the top-right corner beside
 *   workflow and time; the status strip with failures first; or the query editor; free
 *   text, an ID and Search at the foot, which apply everything typed above
 *   them; applied filters as chips; results below.
 * FORM: Jump and Triage Strip, card 2 of 3 dealt, seed key d6ae2091.
 * FINISH: unreviewed and undocumented is unfinished; this build ends with the
 *   finish review, the verdict, DESIGN.md, and every shipping raster carrying
 *   its provenance
 */
import { Monaco } from "@monaco-editor/react";
import { Box, Chip, ToggleButton, ToggleButtonGroup } from "@mui/material";
import CodeIcon from "@mui/icons-material/Code";
import TuneIcon from "@mui/icons-material/Tune";
import { Button, Paper } from "components";
import ResetIcon from "components/icons/ResetIcon";
import SearchIcon from "components/icons/SearchIcon";
import SplitButton from "components/ui/buttons/ConductorSplitButton";
import { DEFAULT_ROWS_PER_PAGE } from "components/ui/DataTable/DataTable";
import { ConductorAutoComplete } from "components/ui/inputs";
import { ConductorCodeBlockInput } from "components/ui/inputs/ConductorCodeBlockInput";
import MuiTypography from "components/ui/MuiTypography";
import _isEqual from "lodash/isEqual";
import _uniq from "lodash/uniq";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useHotkeys } from "react-hotkeys-hook";
import { Navigate } from "react-router";
import { useQueryState } from "react-router-use-location-state";
import { colors } from "theme/tokens/variables";
import { Key } from "ts-key-enum";
import { IObject } from "types/common";
import { WorkflowExecutionStatus } from "types/Execution";
import { TaskExecutionResult } from "types/TaskExecution";
import { WORKFLOW_SEARCH_QUERY_SUGGESTIONS } from "utils/constants/common";
import { ERROR_URL } from "utils/constants/route";
import {
  commonlyUsedDateTime,
  dateToEpoch,
  getSearchDateTime,
} from "utils/date";
import { pluralizeResults } from "utils/helpers";
import { fetchWithContext, useFetchContext } from "plugins/fetch";
import {
  useAuthHeaders,
  useWorkflowNames,
  useWorkflowSearch,
} from "utils/query";
import { getErrors, tryToJson } from "utils/utils";
import { ApiSearchModalIntegration } from "../ApiSearchModalIntegration";
import ResultsTable from "../ResultsTable";
import { DatePickerButton, DatePickerButtonHandle } from "./DatePickerButton";
import { IdField, IdKindChoice } from "./IdField";
import { ExcludeSubToggle } from "./ExcludeSubToggle";
import { FieldTooltip } from "./FieldTooltip";
import { FreeTextField } from "./FreeTextField";
import {
  filtersToQueryText,
  parseQueryText,
  queryMentions,
  splitListParam,
  StructuredFilters,
  structuredClauses,
  unsearchableReason,
} from "./searchQuery";
import { compactFields } from "./searchStyles";
import { StatusStrip } from "./StatusStrip";

const DEFAULT_SORT = "startTime:DESC";
const LAST_72_HOURS = "Last 72 Hours";
const workflowStatuses = Object.values(WorkflowExecutionStatus);
const isMac =
  typeof navigator !== "undefined" &&
  /Mac|iPhone|iPad/.test(navigator.platform);
const SEARCH_SHORTCUT = isMac ? "⌘↵" : "Ctrl+Enter";

/** On phones every control in a filter row takes the full column. */
const phoneFullWidth = {
  "@media (max-width: 599px)": { "& > *": { flex: "1 1 100% !important" } },
} as const;

const last72Hours = () => String(Date.now() - 72 * 60 * 60 * 1000);

export interface ExecutionSearchProps {
  /** Classifier filter passed to /workflow/search ("workflow" | "agent"). */
  classifier?: string;
  /** When set, results are scoped to this agent (adds a workflowType clause). */
  agentName?: string;
  /** Label for the toggle that excludes sub-executions. */
  excludeSubLabel?: string;
}

export default function ExecutionSearch({
  classifier = "workflow",
  agentName,
  excludeSubLabel = "Exclude sub-workflows",
}: ExecutionSearchProps) {
  const fetchContext = useFetchContext();
  const authHeaders = useAuthHeaders();

  // URL state. These keys are unchanged from the previous search, so existing
  // bookmarks and shared links keep working.
  const [asQuery, setAsQuery] = useQueryState("asQuery", false);
  const [queryText, setQueryText] = useQueryState("query", "");
  const [freeText, setFreeText] = useQueryState("freeText", "");
  const [status, setStatus] = useQueryState<string[]>("status", []);
  const [rawWorkflowType, setWorkflowType] = useQueryState<string[]>(
    "workflowType",
    [],
  );
  const [workflowId, setWorkflowId] = useQueryState("workflowId", "");
  const [rawCorrelationIds, setCorrelationIds] = useQueryState<string[]>(
    "correlationIds",
    [],
  );
  const [rawIdempotencyKey, setIdempotencyKey] = useQueryState<string[]>(
    "idempotencyKey",
    [],
  );
  // Older links (and hand-edited URLs) can carry `a,b` in one list param.
  // Commas are never part of a searchable value, so read them as separate
  // values: one chip each, removable on its own.
  const workflowType = useMemo(
    () => splitListParam(rawWorkflowType),
    [rawWorkflowType],
  );
  const correlationIds = useMemo(
    () => splitListParam(rawCorrelationIds),
    [rawCorrelationIds],
  );
  const idempotencyKey = useMemo(
    () => splitListParam(rawIdempotencyKey),
    [rawIdempotencyKey],
  );
  const [excludeSubExecutions, setExcludeSubExecutions] = useQueryState(
    "excludeSubExecutions",
    false,
  );
  const [startTimeFrom, setStartTimeFrom] = useQueryState(
    "startFrom",
    commonlyUsedDateTime("last72Hours").rangeStart,
  );
  const [startTimeTo, setStartTimeTo] = useQueryState("startTo", "");
  const [endTimeFrom, setEndTimeFrom] = useQueryState("endTimeFrom", "");
  const [endTimeTo, setEndTimeTo] = useQueryState("endTimeTo", "");
  const [modifiedFrom] = useQueryState("modifiedFrom", "");
  const [modifiedTo] = useQueryState("modifiedTo", "");
  const [page, setPage] = useQueryState("page", 1);
  const [rowsPerPage, setRowsPerPage] = useQueryState(
    "rowsPerPage",
    DEFAULT_ROWS_PER_PAGE,
  );
  const [sort, setSort] = useQueryState("sort", DEFAULT_SORT);
  const [showCodeDialog, setShowCodeDialog] = useQueryState("displayCode", "");

  const [nameError, setNameError] = useState<string | null>(null);

  // An ID typed but not yet applied. Search (or Enter in the field) turns it
  // into a filter chip.
  const [idDraft, setIdDraft] = useState("");
  const [idKind, setIdKind] = useState<IdKindChoice>("auto");
  const [idChecking, setIdChecking] = useState(false);
  const [idNotice, setIdNotice] = useState<{ text: string; error?: boolean }>();

  // Query text being edited; applied to the URL on Search.
  const [queryDraft, setQueryDraft] = useState(queryText);
  useEffect(() => setQueryDraft(queryText), [queryText]);
  const queryDirty = queryDraft.trim() !== queryText.trim();

  // With no startFrom in the URL the range is the 72-hour default; say so in
  // words, as Reset all does, rather than as a long absolute timestamp.
  const [fromDisplayTime, setFromDisplayTime] = useState(() =>
    startTimeFrom &&
    new URLSearchParams(window.location.search).has("startFrom")
      ? getSearchDateTime(startTimeFrom, startTimeTo)
      : LAST_72_HOURS,
  );
  const [toDisplayTime, setToDisplayTime] = useState(
    endTimeTo ? getSearchDateTime(endTimeFrom, endTimeTo) : "Select time range",
  );
  const recentSearches =
    (tryToJson(localStorage.getItem("recentTaskSearch")) as {
      start: string;
      end: string;
    }) || {};

  const startPickerRef = useRef<DatePickerButtonHandle>(null);
  const endPickerRef = useRef<DatePickerButtonHandle>(null);
  const disposeCompletionsRef = useRef<null | (() => void)>(null);
  useEffect(() => () => disposeCompletionsRef.current?.(), []);

  const workflowNames: string[] = useWorkflowNames();
  const sortedWorkflowNames = useMemo(
    () =>
      [...workflowNames].sort((a, b) =>
        a.toLowerCase().localeCompare(b.toLowerCase()),
      ),
    [workflowNames],
  );

  const structured: StructuredFilters = {
    workflowType,
    workflowId,
    correlationIds,
    idempotencyKey,
    excludeSubExecutions,
    status,
  };

  const statusInQuery = queryMentions(queryText, "status");
  const startInQuery = queryMentions(queryText, "startTime");
  const endInQuery = queryMentions(queryText, "endTime");

  const buildQuery = useCallback(() => {
    const clauses = structuredClauses(
      {
        workflowType,
        workflowId,
        correlationIds,
        idempotencyKey,
        excludeSubExecutions,
        status,
      },
      { includeStatus: !statusInQuery },
    );
    if (!startInQuery) {
      if (startTimeFrom)
        clauses.push(`startTime>${dateToEpoch(startTimeFrom)}`);
      if (startTimeTo) clauses.push(`startTime<${dateToEpoch(startTimeTo)}`);
    }
    if (!endInQuery) {
      if (endTimeFrom) clauses.push(`endTime>${dateToEpoch(endTimeFrom)}`);
      if (endTimeTo) clauses.push(`endTime<${dateToEpoch(endTimeTo)}`);
    }
    if (modifiedFrom) clauses.push(`modifiedTime>${modifiedFrom}`);
    if (modifiedTo) clauses.push(`modifiedTime<${modifiedTo}`);
    if (agentName) clauses.push(`workflowType IN (${agentName})`);
    if (queryText.trim()) clauses.push(queryText.trim());
    return {
      query: clauses.join(" AND "),
      freeText: freeText.trim() ? freeText.trim() : "*",
    };
  }, [
    workflowType,
    workflowId,
    correlationIds,
    idempotencyKey,
    excludeSubExecutions,
    status,
    statusInQuery,
    startInQuery,
    endInQuery,
    startTimeFrom,
    startTimeTo,
    endTimeFrom,
    endTimeTo,
    modifiedFrom,
    modifiedTo,
    agentName,
    queryText,
    freeText,
  ]);

  const currentQuery = useMemo(() => buildQuery(), [buildQuery]);
  const lastSearched = useRef(currentQuery);

  // Row actions (bulk retry, terminate...) report through a toast; a failed
  // search replaces the rows instead, so the two are kept apart.
  const [actionError, setActionError] = useState<IObject | null>(null);
  const [failureMessage, setFailureMessage] = useState<string | undefined>();
  const [unauthorized, setUnauthorized] = useState<{
    message?: string;
    error?: string;
  } | null>(null);

  const {
    data: resultObj,
    error,
    isFetching,
    refetch,
  } = useWorkflowSearch(
    {
      page,
      rowsPerPage,
      sort,
      query: currentQuery.query,
      freeText: currentQuery.freeText,
      classifier,
    },
    {},
    {
      onError: (err: any) => {
        if (!err) return;
        getErrors(err as Response)
          .then((result) =>
            setFailureMessage(
              result?.["workflowName"] === "must not be empty"
                ? "Workflow name should not be empty"
                : result?.message,
            ),
          )
          .catch(() => setFailureMessage(undefined));
      },
      staleTime: 0,
    },
  );

  useEffect(() => {
    if (error?.status !== 401) return;
    (error as Response)
      .clone()
      .json()
      .then(setUnauthorized)
      .catch(() => setUnauthorized({}));
  }, [error]);

  // Old links can carry structured filters together with asQuery=true. Fold
  // them into the query text once so Query mode shows everything that applies.
  useEffect(() => {
    if (!asQuery) return;
    const folded = filtersToQueryText(structured, queryText);
    if (folded !== queryText.trim()) enterQueryMode();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const rememberTimeRange = () => {
    if (startTimeFrom || startTimeTo || endTimeFrom || endTimeTo) {
      localStorage.setItem(
        "recentTaskSearch",
        JSON.stringify({
          start: startTimeFrom || startTimeTo,
          end: endTimeTo || endTimeFrom,
        }),
      );
    }
  };

  /**
   * Adds the drafted ID as a filter. With "Any ID" the server is asked whether
   * it is a workflow ID; if no run has it, it is used as a correlation ID.
   * Returns false when the ID could not be applied (the field says why).
   */
  const applyIdDraft = async (): Promise<boolean> => {
    const value = idDraft.trim();
    let kind = idKind;
    let note: string | undefined;
    if (kind !== "workflowId") {
      const refused = unsearchableReason(value);
      if (refused) {
        setIdNotice({ text: refused, error: true });
        return false;
      }
    }
    if (kind === "auto") {
      setIdChecking(true);
      try {
        await fetchWithContext(
          `/workflow/${encodeURIComponent(value)}?includeTasks=false`,
          fetchContext,
          { headers: authHeaders },
        );
        kind = "workflowId";
      } catch (err: unknown) {
        if ((err as Response)?.status !== 404) {
          setIdNotice({
            text: "Couldn't check this ID with the server. Pick its type from the menu in the field and search again.",
            error: true,
          });
          return false;
        }
        kind = "correlationId";
        note = `No run has workflow ID ${value}, so it's used as a correlation ID.`;
      } finally {
        setIdChecking(false);
      }
    }
    // Reset the page in the same tick as the filter write. A URL write made
    // after a render (e.g. after the caller awaits this function) reads a
    // stale query string under some routers and drops the new filter.
    if (page !== 1) setPage(1);
    if (asQuery) {
      const clause = `${kind} IN (${value})`;
      const text = queryDraft.trim()
        ? `${queryDraft.trim()} AND ${clause}`
        : clause;
      setQueryText(text);
      setQueryDraft(text);
    } else if (kind === "workflowId") {
      setWorkflowId(value);
    } else if (kind === "correlationId") {
      setCorrelationIds(_uniq([...correlationIds, value]));
    } else {
      setIdempotencyKey(_uniq([...idempotencyKey, value]));
    }
    setIdDraft("");
    setIdNotice(note ? { text: note } : undefined);
    return true;
  };

  /**
   * Applies everything drafted (the ID, the query text) and runs the search,
   * even if nothing changed.
   */
  const runSearch = async () => {
    if (idChecking) return;
    if (idDraft.trim()) {
      if (!(await applyIdDraft())) return;
      // The new filter changes the query, which fetches on its own.
      rememberTimeRange();
      return;
    }
    const nothingChanged =
      !queryDirty && page === 1 && _isEqual(lastSearched.current, currentQuery);
    if (queryDirty) setQueryText(queryDraft.trim());
    setPage(1);
    lastSearched.current = currentQuery;
    if (nothingChanged) refetch();
    rememberTimeRange();
  };

  useHotkeys(
    `${Key.Meta}+${Key.Enter}, ${Key.Control}+${Key.Enter}`,
    (e) => {
      e.preventDefault();
      runSearch();
    },
    { enableOnFormTags: ["INPUT", "TEXTAREA", "SELECT"] },
  );

  const clearStructured = () => {
    setWorkflowType([]);
    setWorkflowId("");
    setCorrelationIds([]);
    setIdempotencyKey([]);
    setExcludeSubExecutions(false);
  };

  function enterQueryMode() {
    const text = filtersToQueryText(structured, queryText);
    clearStructured();
    setQueryText(text);
    setQueryDraft(text);
    setPage(1);
    setAsQuery(true);
  }

  const enterFiltersMode = () => {
    const { filters, remainder } = parseQueryText(queryDraft);
    setWorkflowType(filters.workflowType ?? []);
    setWorkflowId(filters.workflowId ?? "");
    setCorrelationIds(filters.correlationIds ?? []);
    setIdempotencyKey(filters.idempotencyKey ?? []);
    setExcludeSubExecutions(filters.excludeSubExecutions ?? false);
    if (filters.status) setStatus(_uniq(filters.status));
    setQueryText(remainder);
    setQueryDraft(remainder);
    setPage(1);
    setAsQuery(false);
  };

  const handleReset = () => {
    clearStructured();
    setIdDraft("");
    setIdNotice(undefined);
    setStatus([]);
    setFreeText("");
    setQueryText("");
    setQueryDraft("");
    setStartTimeFrom(last72Hours());
    setStartTimeTo("");
    setEndTimeFrom("");
    setEndTimeTo("");
    setFromDisplayTime(LAST_72_HOURS);
    setToDisplayTime("Select time range");
    setPage(1);
  };

  const onStartFromChange = (val: string) => {
    setStartTimeFrom(val ? String(dateToEpoch(val)) : "");
    setPage(1);
  };
  const onStartToChange = (val: string) => {
    setStartTimeTo(val ? String(dateToEpoch(val)) : "");
    setPage(1);
  };
  const onEndFromChange = (val: string) => {
    setEndTimeFrom(val ? String(dateToEpoch(val)) : "");
    setPage(1);
  };
  const onEndToChange = (val: string) => {
    setEndTimeTo(val ? String(dateToEpoch(val)) : "");
    setPage(1);
  };

  const filterOn = currentQuery.query !== "" || currentQuery.freeText !== "*";

  if (unauthorized) {
    return (
      <Navigate
        to={
          unauthorized.message
            ? `${ERROR_URL}?message=${unauthorized.message}&error=${unauthorized.error}`
            : ERROR_URL
        }
      />
    );
  }

  const timePickers = (
    <>
      <DatePickerButton
        ref={startPickerRef}
        onOpen={() => endPickerRef.current?.close()}
        startTime={startTimeFrom}
        onStartFromChange={onStartFromChange}
        startTimeEnd={startTimeTo}
        onStartToChange={onStartToChange}
        fromDisplayTime={fromDisplayTime}
        setFromDisplayTime={setFromDisplayTime}
        recentSearches={recentSearches}
        startTimeLabel="Started"
        disabled={startInQuery}
      />
      <DatePickerButton
        ref={endPickerRef}
        onOpen={() => startPickerRef.current?.close()}
        startTime={endTimeFrom}
        onStartFromChange={onEndFromChange}
        startTimeEnd={endTimeTo}
        onStartToChange={onEndToChange}
        fromDisplayTime={toDisplayTime}
        setFromDisplayTime={setToDisplayTime}
        recentSearches={recentSearches}
        startTimeLabel="Ended"
        disabled={endInQuery}
      />
    </>
  );

  const appliedChips: { key: string; label: string; onDelete: () => void }[] =
    asQuery
      ? []
      : [
          ...(workflowId
            ? [
                {
                  key: "workflowId",
                  label: `Workflow ID: ${workflowId}`,
                  onDelete: () => setWorkflowId(""),
                },
              ]
            : []),
          ...correlationIds.map((id) => ({
            key: `corr-${id}`,
            label: `Correlation ID: ${id}`,
            onDelete: () =>
              setCorrelationIds(correlationIds.filter((c) => c !== id)),
          })),
          ...idempotencyKey.map((k) => ({
            key: `idem-${k}`,
            label: `Idempotency key: ${k}`,
            onDelete: () =>
              setIdempotencyKey(idempotencyKey.filter((c) => c !== k)),
          })),
          ...(queryText
            ? [
                {
                  key: "query",
                  label: `Query: ${queryText}`,
                  onDelete: () => {
                    setQueryText("");
                    setQueryDraft("");
                  },
                },
              ]
            : []),
        ];

  const searchActions = (
    <Box
      sx={{
        display: "flex",
        alignItems: "center",
        gap: 2,
        ml: "auto",
        pl: { xs: 0, sm: 2 },
      }}
    >
      <Button
        id="reset-workflow-btn"
        variant="text"
        color="secondary"
        startIcon={<ResetIcon />}
        onClick={handleReset}
      >
        Reset all
      </Button>
      <SplitButton
        id="search-workflow-btn"
        startIcon={<SearchIcon />}
        tooltip={`Search (${SEARCH_SHORTCUT})`}
        options={[
          {
            label: "Show as code",
            onClick: () => setShowCodeDialog("active"),
          },
        ]}
        primaryOnClick={runSearch}
      >
        Search
      </SplitButton>
    </Box>
  );

  const tableTitle = (result: TaskExecutionResult | undefined) =>
    result?.results ? (
      <Box sx={{ display: "flex", alignItems: "baseline", gap: 2 }}>
        <MuiTypography fontWeight={400} fontSize={14}>
          {pluralizeResults(result.results.length)}
        </MuiTypography>
        <MuiTypography color={colors.gray06} fontSize={12}>
          of {result.totalHits}
        </MuiTypography>
      </Box>
    ) : undefined;

  return (
    <>
      {showCodeDialog && (
        <ApiSearchModalIntegration
          onClose={() => setShowCodeDialog("")}
          buildQueryOutput={{
            start: (page - 1) * rowsPerPage,
            size: rowsPerPage,
            sort,
            freeText,
            query: currentQuery.query,
          }}
        />
      )}

      <Paper
        variant="outlined"
        sx={{
          mb: 4,
          overflow: "visible",
          // The mode switch placement follows the card's width, not the
          // viewport's, so it holds whether or not the sidebar is open.
          containerType: "inline-size",
          containerName: "execution-search",
        }}
      >
        <Box sx={{ px: 5, pt: 5, pb: 4 }}>
          {/* Primary: which workflow, and when, beside the mode switch. The
              switch keeps the top-right corner; below a phone-width card it
              takes the top line and the fields drop beneath it. */}
          <Box
            sx={{
              display: "grid",
              gridTemplateColumns: "minmax(0, 1fr) auto",
              alignItems: "start",
              columnGap: 4,
              rowGap: 3,
              "@container execution-search (max-width: 599px)": {
                gridTemplateColumns: "minmax(0, 1fr)",
              },
            }}
          >
            {/* The mode switch holds the card's top-right corner at every
                width. Solid blue on the selected half, against the grey
                outlined fields, so it reads as choosing how to search rather
                than as one more filter. */}
            <Box
              sx={{
                gridColumn: 2,
                gridRow: 1,
                display: "flex",
                alignItems: "center",
                justifyContent: "flex-end",
                gap: 2,
                "@container execution-search (max-width: 599px)": {
                  gridColumn: 1,
                  justifyContent: "space-between",
                },
              }}
            >
              <Box
                component="span"
                id="search-mode-label"
                sx={{ fontSize: 13, fontWeight: 500, color: "text.primary" }}
              >
                Search with
              </Box>
              <ToggleButtonGroup
                exclusive
                size="small"
                value={asQuery ? "query" : "filters"}
                aria-labelledby="search-mode-label"
                onChange={(_e, next) => {
                  if (next === "query" && !asQuery) enterQueryMode();
                  if (next === "filters" && asQuery) enterFiltersMode();
                }}
                sx={{
                  p: 0.5,
                  gap: 0.5,
                  borderRadius: "6px",
                  border: `1px solid ${colors.blueXLight}`,
                  backgroundColor: colors.blueXXLight,
                  "& .MuiToggleButton-root": {
                    height: 30,
                    px: 3,
                    gap: 1.5,
                    border: 0,
                    borderRadius: "4px !important",
                    textTransform: "none",
                    fontSize: 13,
                    // One weight for both halves, so switching never shifts them.
                    fontWeight: 600,
                    color: colors.blueLightMode,
                    "&:hover": { backgroundColor: colors.blueXXLight },
                    "&.Mui-selected, &.Mui-selected:hover": {
                      backgroundColor: colors.blueLightMode,
                      color: colors.white,
                    },
                    "&.Mui-focusVisible": {
                      outline: `2px solid ${colors.blueLight}`,
                      outlineOffset: 2,
                    },
                  },
                }}
              >
                <ToggleButton
                  value="filters"
                  id="search-mode-filters"
                  disableRipple
                >
                  <TuneIcon sx={{ fontSize: 16 }} />
                  Filters
                </ToggleButton>
                <ToggleButton
                  value="query"
                  id="search-mode-query"
                  disableRipple
                >
                  <CodeIcon sx={{ fontSize: 16 }} />
                  Query
                </ToggleButton>
              </ToggleButtonGroup>
            </Box>
            <Box
              sx={{
                gridColumn: 1,
                gridRow: 1,
                "@container execution-search (max-width: 599px)": {
                  gridRow: 2,
                },
                display: "flex",
                flexWrap: "wrap",
                alignItems: "center",
                gap: 2,
                ...phoneFullWidth,
                ...compactFields,
              }}
            >
              {!agentName && !asQuery && (
                <FieldTooltip
                  text={nameError}
                  error
                  open={Boolean(nameError)}
                  autoHideMs={8000}
                  describedById="workflow-search-name-error"
                >
                  <Box sx={{ flex: "1 1 220px", minWidth: 200 }}>
                    <ConductorAutoComplete
                      fullWidth
                      id="workflow-search-name-dropdown"
                      size="small"
                      label="Workflow name"
                      options={sortedWorkflowNames}
                      multiple
                      freeSolo
                      value={workflowType}
                      onChange={(_e: unknown, val: string[]) => {
                        const refused = val.find(unsearchableReason);
                        setNameError(
                          refused ? unsearchableReason(refused) : null,
                        );
                        setWorkflowType(
                          val.filter((v) => !unsearchableReason(v)),
                        );
                        setPage(1);
                      }}
                      conductorInputProps={{
                        placeholder:
                          workflowType.length === 0
                            ? "Any workflow. Use * for partial names, like order_*"
                            : undefined,
                        error: Boolean(nameError),
                      }}
                    />
                  </Box>
                </FieldTooltip>
              )}
              {timePickers}
            </Box>
          </Box>

          {/* Triage by state, shared by both modes. */}
          <Box sx={{ mt: 3 }}>
            <Box
              sx={{
                display: "flex",
                flexWrap: "wrap",
                alignItems: "center",
                justifyContent: "space-between",
                gap: 2,
              }}
            >
              <StatusStrip
                status={status}
                onChange={(next) => {
                  setStatus(next);
                  setPage(1);
                }}
                disabledReason={
                  statusInQuery
                    ? "Your query sets status. Edit it there, or remove it to use these buttons."
                    : undefined
                }
              />
              {!asQuery && (
                <ExcludeSubToggle
                  checked={excludeSubExecutions}
                  label={excludeSubLabel}
                  onChange={(checked) => {
                    setExcludeSubExecutions(checked);
                    setPage(1);
                  }}
                />
              )}
            </Box>
          </Box>

          {asQuery && (
            <Box sx={{ mt: 4 }}>
              <ConductorCodeBlockInput
                label="Query"
                language="sql"
                minHeight={60}
                value={queryDraft}
                onChange={setQueryDraft}
                autoFocus
                options={{ lineNumbers: "off", wordWrap: "on" }}
                beforeMount={(monaco: Monaco) => {
                  disposeCompletionsRef.current?.();
                  const disposable =
                    monaco.languages.registerCompletionItemProvider("sql", {
                      provideCompletionItems: () => ({
                        suggestions: [
                          ...WORKFLOW_SEARCH_QUERY_SUGGESTIONS,
                          "workflowType",
                          ...workflowStatuses,
                          ...workflowNames,
                        ].map((label) => ({
                          label,
                          kind: monaco.languages.CompletionItemKind.Value,
                          insertText: label,
                        })) as any,
                      }),
                    });
                  // Keep dispose bound to its disposable.
                  disposeCompletionsRef.current = () => disposable.dispose();
                }}
              />
              <Box
                sx={{
                  display: "flex",
                  flexWrap: "wrap",
                  justifyContent: "space-between",
                  gap: 2,
                  mt: 1.5,
                  px: 2,
                  fontSize: 12,
                }}
              >
                <MuiTypography
                  sx={{
                    fontFamily:
                      "source-code-pro, Menlo, Monaco, Consolas, monospace",
                    fontSize: 12,
                    color: colors.gray06,
                  }}
                >
                  <Box
                    component="span"
                    sx={{ fontFamily: "Lexend, sans-serif" }}
                  >
                    Example:{" "}
                  </Box>
                  <Box component="code" sx={{ fontFamily: "inherit" }}>
                    workflowType IN (order_flow) AND correlationId IN (abc-123)
                    AND output.code = 500
                  </Box>
                </MuiTypography>
                <MuiTypography
                  aria-live="polite"
                  sx={{
                    fontSize: 12,
                    color: queryDirty ? colors.blueLightMode : colors.gray06,
                    fontWeight: queryDirty ? 500 : 300,
                  }}
                >
                  {queryDirty
                    ? `Edited. Press Search or ${SEARCH_SHORTCUT} to apply.`
                    : "Operators: = != > < IN BETWEEN STARTS_WITH. Join clauses with AND."}
                </MuiTypography>
              </Box>
            </Box>
          )}

          {/* Secondary: text search, a known ID, and Search, which applies
              both. */}
          <Box
            sx={{
              display: "flex",
              flexWrap: "wrap",
              alignItems: "flex-start",
              gap: 2,
              mt: 3,
              ...phoneFullWidth,
              ...compactFields,
            }}
          >
            <FreeTextField
              id={
                asQuery
                  ? "workflow-search-free-text-query"
                  : "workflow-search-free-text"
              }
              value={freeText}
              onCommit={(v) => {
                setFreeText(v);
                setPage(1);
              }}
            />
            <IdField
              value={idDraft}
              onChange={(v) => {
                setIdDraft(v);
                setIdNotice(undefined);
              }}
              kind={idKind}
              onKindChange={(k) => {
                setIdKind(k);
                setIdNotice(undefined);
              }}
              onSubmit={runSearch}
              checking={idChecking}
              notice={idNotice}
            />
            {searchActions}
          </Box>

          {appliedChips.length > 0 && (
            <Box
              role="list"
              aria-label="Applied filters"
              sx={{ display: "flex", flexWrap: "wrap", gap: 1, mt: 3 }}
            >
              {appliedChips.map((chip) => (
                <Chip
                  role="listitem"
                  key={chip.key}
                  label={chip.label}
                  onDelete={chip.onDelete}
                  title={chip.label}
                  sx={{
                    maxWidth: 360,
                    backgroundColor: colors.gray13,
                    color: colors.black,
                    "& .MuiChip-deleteIcon": {
                      fill: colors.gray05,
                      backgroundColor: "transparent",
                      borderLeftColor: colors.blackXXLight,
                    },
                    "& .MuiChip-deleteIcon:hover": { fill: colors.black },
                  }}
                />
              ))}
            </Box>
          )}
        </Box>
      </Paper>

      <ResultsTable
        title={tableTitle(resultObj)}
        resultObj={resultObj}
        error={actionError}
        searchFailure={
          error && error.status !== 401
            ? {
                status: error.status,
                message: failureMessage ?? error.statusText,
              }
            : null
        }
        onRetry={() => refetch()}
        busy={isFetching}
        page={page}
        rowsPerPage={rowsPerPage}
        setPage={setPage}
        setSort={(column: string, direction: string) => {
          const next = `${column}:${direction.toUpperCase()}`;
          if (sort !== next) {
            setPage(1);
            setSort(next);
          }
        }}
        showMore
        refetchExecution={refetch}
        handleError={setActionError}
        handleClearError={() => setActionError(null)}
        filterOn={filterOn}
        handleReset={handleReset}
        setRowsPerPage={(rows: number) => {
          setPage(1);
          setRowsPerPage(rows);
        }}
      />
    </>
  );
}
