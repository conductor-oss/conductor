import { fetchWithContext, useFetchContext } from "plugins/fetch";
import qs from "qs";
import { useMemo } from "react";
import { useQuery } from "react-query";
import { IScheduleDto, SchedulerSearchResult } from "types/Schedulers";
import { STALE_TIME_SEARCH, useAuthHeaders } from "utils/query";

const SCHEDULER_SEARCH_PATH = "/scheduler/schedules/search?";
/** Server-side cap for scheduler search page size. */
const SCHEDULER_SEARCH_MAX_SIZE = 1000;

/** Full schedule list (used by Scheduler Executions name dropdown / similar lookups). */
export const useGetSchedulerDefinitions = () => {
  const fetchContext = useFetchContext();
  const fetchParams = { headers: useAuthHeaders() };

  return useQuery<IScheduleDto[]>(
    [fetchContext.stack, SCHEDULER_SEARCH_PATH, "all-names"],
    async () => {
      const path =
        SCHEDULER_SEARCH_PATH +
        qs.stringify({ start: 0, size: SCHEDULER_SEARCH_MAX_SIZE });
      const result = (await fetchWithContext(
        path,
        fetchContext,
        fetchParams,
      )) as SchedulerSearchResult | null;
      return result?.results ?? [];
    },
    {
      enabled: fetchContext.ready,
      keepPreviousData: true,
      staleTime: STALE_TIME_SEARCH,
      retry: (failureCount: number, error: any) => {
        if (error?.status >= 400 && error.status < 500) {
          return false;
        }
        return failureCount > 3;
      },
    },
  );
};

export interface SchedulerSearchParams {
  start?: number;
  size?: number;
  sort?: string;
  workflowName?: string;
  /**
   * Quick search. The backend matches it against the schedule name, the workflow
   * name, the definition body and the schedule's tags.
   */
  freeText?: string;
  paused?: boolean;
}

export const useGetSchedulerDefinitionsWithPagination = (
  searchParams: SchedulerSearchParams,
) => {
  const fetchContext = useFetchContext();
  const fetchParams = { headers: useAuthHeaders() };

  return useQuery<SchedulerSearchResult>(
    [fetchContext.stack, SCHEDULER_SEARCH_PATH, searchParams],
    () => {
      const params = {
        start: searchParams.start ?? 0,
        size: searchParams.size ?? 100,
        ...(searchParams.sort && { sort: searchParams.sort }),
        ...(searchParams.workflowName && {
          workflowName: searchParams.workflowName,
        }),
        // Quick search. The two backends implement different halves of this, so
        // each gets the parameter it understands and ignores the other's:
        //
        //  - enterprise binds "freeText" (name, workflow name, definition body
        //    and tags) and "name" (name-only LIKE). Sending the text as "name"
        //    is what stopped tags matching, and "name" must not ride along with
        //    freeText either -- the DAO ANDs the two clauses, so a schedule
        //    found only by its tag would be filtered out again by the name.
        //  - OSS binds "scheduleName" (name-only LIKE) and accepts freeText but
        //    ignores it in every DAO, so it must keep getting scheduleName or
        //    quick search there stops filtering at all.
        ...(searchParams.freeText && {
          freeText: searchParams.freeText,
          scheduleName: searchParams.freeText,
        }),
        ...(searchParams.paused !== undefined && {
          paused: searchParams.paused,
        }),
      };
      const path = SCHEDULER_SEARCH_PATH + qs.stringify(params);
      return fetchWithContext(path, fetchContext, fetchParams);
    },
    {
      enabled: fetchContext.ready,
      keepPreviousData: true,
      staleTime: STALE_TIME_SEARCH,
      retry: (failureCount: number, error: any) => {
        if (error?.status >= 400 && error.status < 500) {
          return false;
        }
        return failureCount > 3;
      },
    },
  );
};

export function useScheduleNames() {
  const { data } = useGetSchedulerDefinitions();
  return useMemo(() => (data ? data.map((def) => def.name) : []), [data]);
}
