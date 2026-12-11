import fastDeepEqual from "fast-deep-equal";
import _get from "lodash/get";
import type { Selector, SortFunction } from "react-data-table-component";
import { TableColumn } from "react-data-table-component";
import { timestampRenderer } from "utils/index";
import { FilterObjectItem } from "./state/types";
import {
  ColumnCustomType,
  Format,
  LegacyColumn,
  RenderableColumn,
} from "./types";

type ColumnWithLabel = TableColumn<any> & { label?: string };

export const getColumnLabelById = (
  columnId: string,
  columns: ColumnWithLabel[],
) => {
  const col = columns.find(
    (c: ColumnWithLabel) => c.id === columnId || c.name === columnId,
  );
  return col?.label || col?.name;
};
export const getColumnLabel = (col: ColumnWithLabel) =>
  (col?.label || col.name!) as string;

export const getColumnId = (col: TableColumn<any>): string => {
  return col.id as string;
};

const compareString = (preString: string, curString: string) =>
  preString.toLowerCase().localeCompare(curString.toLowerCase());

/**
 * react-data-table-component sorts with raw < and >, i.e. UTF-16 code-unit
 * order: digits, then A-Z, then "_", then a-z. So "Order_Processing" and
 * "orderProcessing" sorted rows apart, "task_10" came before "task_2", and --
 * worst -- undefined compared equal to every value (neither < nor >), leaving
 * nullable columns such as outputData.subWorkflowId effectively unsorted.
 *
 * The filter dropdown already sorts case-insensitively via compareString; this
 * brings the table itself in line.
 */
const collator = new Intl.Collator(undefined, {
  numeric: true,
  sensitivity: "base",
});

const isEmptyValue = (value: unknown) =>
  value === null || value === undefined || value === "";

export const compareValues = (a: unknown, b: unknown): number => {
  if (typeof a === "number" && typeof b === "number") return a - b;
  if (typeof a === "boolean" && typeof b === "boolean") {
    return Number(a) - Number(b);
  }
  return collator.compare(String(a), String(b));
};

/**
 * Table-level sortFunction. Empty cells always sort last, in both directions,
 * so a mostly-empty column stays readable either way -- which is why the
 * direction is applied to the comparison here rather than by negating the
 * whole result.
 *
 * A column's own sortFunction still wins: RDT checks that first and only falls
 * back to this.
 */
export const sortRows: SortFunction<any> = (rows, selector, sortDirection) => {
  // SortOrder is re-exported as a type only, so compare its string value.
  const factor = String(sortDirection) === "desc" ? -1 : 1;
  return rows.sort((a, b) => {
    const aValue = selector(a);
    const bValue = selector(b);
    const aEmpty = isEmptyValue(aValue);
    const bEmpty = isEmptyValue(bValue);
    if (aEmpty || bEmpty) {
      if (aEmpty && bEmpty) return 0;
      return aEmpty ? 1 : -1;
    }
    return factor * compareValues(aValue, bValue);
  });
};

/**
 * Accessor used for sorting, and for quick-search on columns that have no
 * format. It has to resolve the same path formatForColumn renders -- these two
 * drifted apart once, and because only this one used plain bracket access,
 * dot-path columns such as "workflowTask.type" resolved to undefined for every
 * row and sorted as if all values were equal, while still displaying fine.
 */

export const defaultFilterItemsSorter = (filteredItems: any[]) =>
  filteredItems?.sort((preValue, curValue) => {
    if (preValue.updateTime) {
      if (curValue.updateTime) {
        return curValue.updateTime - preValue.updateTime;
      }

      if (curValue.createTime) {
        return curValue.createTime - preValue.updateTime;
      }
    } else if (preValue.createTime) {
      if (curValue.updateTime) {
        return curValue.updateTime - preValue.createTime;
      }

      if (curValue.createTime) {
        return curValue.createTime - preValue.createTime;
      }
    } else if (preValue.size && curValue.size) {
      return curValue.size - preValue.size;
    }
    // Compare name
    else if (preValue.name && curValue.name) {
      return compareString(preValue.name, curValue.name);
    }
    // Compare id (for group)
    else if (preValue.id && curValue.id) {
      return compareString(preValue.id, curValue.id);
    }

    return 0;
  });

export const booleanRenderer = (value: boolean) => (value ? "Yes" : "No");

export const selectorForColumn = (column: LegacyColumn): Selector<any> =>
  column.selector ?? ((row: any) => _get(row, column.name as string));

export const formatForColumn = (column: LegacyColumn): Format<any> => {
  if (column?.type === ColumnCustomType.DATE) {
    return (row: any) => timestampRenderer(_get(row, column.name as string));
  } else if (column?.type === ColumnCustomType.JSON) {
    return (row: any) => JSON.stringify(_get(row, column.name as string));
  }

  if (column?.renderer) {
    return (row: any) =>
      column.renderer!(_get(row, column.name as string), row);
  }
  return (row: any) => {
    const value = _get(row, column.name as string);
    // React renders nothing for raw booleans, so label them like the filter does
    return typeof value === "boolean" ? booleanRenderer(value) : value;
  };
};

export const createDefaultFilterObject = (
  renderedColumns: RenderableColumn[],
): FilterObjectItem | undefined => {
  const maybeColumnName = renderedColumns.find(
    (col: LegacyColumn) => col.searchable !== false,
  )?.id;
  if (maybeColumnName) {
    return {
      columnName: maybeColumnName,
      substring: "",
    };
  }
};

export const getNestedValue = <T>(obj: T, path: string): unknown => {
  return path.split(".").reduce((acc: any, part) => acc && acc[part], obj);
};

export const dynamicSort = <T>({
  objA,
  objB,
  propertyPath,
}: {
  objA: T;
  objB: T;
  propertyPath: string;
}): number => {
  const valueA = getNestedValue(objA, propertyPath);
  const valueB = getNestedValue(objB, propertyPath);

  if (
    valueA === undefined ||
    valueA === null ||
    valueB === undefined ||
    valueB === null
  ) {
    if (valueA === valueB) {
      return 0;
    }

    return valueA === undefined || valueA === null ? 1 : -1;
  }

  if (typeof valueA === "string" && typeof valueB === "string") {
    return valueA.toLowerCase().localeCompare(valueB.toLowerCase());
  }

  if (typeof valueA === "number" && typeof valueB === "number") {
    return valueA - valueB;
  }

  if (typeof valueA === "boolean" && typeof valueB === "boolean") {
    return valueA === valueB ? 0 : valueA ? -1 : 1;
  }

  if (Array.isArray(valueA) && Array.isArray(valueB)) {
    return Math.sign(valueA.length - valueB.length);
  }

  if (typeof valueA === "object" && typeof valueB === "object") {
    const result = fastDeepEqual(valueA, valueB);

    return result ? 0 : 1;
  }

  return valueA.toString().localeCompare(valueB.toString());
};
