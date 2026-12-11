import {
  Box,
  Link,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableRow,
  Tooltip,
} from "@mui/material";
import { Paper } from "components";
import MuiTypography from "components/ui/MuiTypography";
import { WorkflowExecution } from "types/Execution";
import { recordedValuesOf, shortType, valueText } from "./recorded";

const mono = {
  fontFamily: "monospace",
  fontSize: "13px",
};

/**
 * The values a native workflow's code recorded with once(), now() and random(): what each
 * returned the first time, which every later run of the code is given back.
 */
export default function RecordedValues({
  execution,
  selectTask,
}: {
  execution: WorkflowExecution;
  selectTask?: (task: { taskId?: string }) => void;
}) {
  const values = recordedValuesOf(execution);
  return (
    <Paper sx={{ minHeight: 300, p: 3 }} elevation={0}>
      <MuiTypography sx={{ fontSize: "13px", opacity: 0.75, mb: 2 }}>
        What the code got from <code>once(…)</code>, <code>now()</code> and{" "}
        <code>random()</code> the first time it reached them. Every later run of
        the code, after a restart, a retry or a rerun, is given these back. They
        are not tasks.
      </MuiTypography>
      {values.length === 0 ? (
        <MuiTypography sx={{ fontSize: "14px" }}>
          The code has recorded no values yet.
        </MuiTypography>
      ) : (
        <Table size="small" aria-label="recorded values">
          <TableHead>
            <TableRow
              sx={{
                "& th": { fontSize: "12px", fontWeight: 700 },
              }}
            >
              <TableCell sx={{ width: "18%" }}>Name</TableCell>
              <TableCell>Value</TableCell>
              <TableCell sx={{ width: "12%" }}>Type</TableCell>
              <TableCell sx={{ width: "24%" }}>Recorded</TableCell>
            </TableRow>
          </TableHead>
          <TableBody>
            {values.map((v) => (
              <TableRow key={`${v.continuation}/${v.name}`}>
                <TableCell sx={{ ...mono, fontWeight: 600 }}>
                  {v.name}
                </TableCell>
                <TableCell sx={{ ...mono, wordBreak: "break-all" }}>
                  {valueText(v.value)}
                </TableCell>
                <TableCell sx={mono}>
                  <Tooltip title={v.type ?? ""}>
                    <span>{shortType(v.type)}</span>
                  </Tooltip>
                </TableCell>
                <TableCell sx={{ fontSize: "13px" }}>
                  <Box component="span" sx={{ opacity: 0.75 }}>
                    {v.continuation}
                  </Box>{" "}
                  {v.afterTask ? (
                    <>
                      after{" "}
                      {selectTask && v.afterTaskId ? (
                        <Link
                          component="button"
                          sx={{ fontSize: "13px", verticalAlign: "baseline" }}
                          onClick={() => selectTask({ taskId: v.afterTaskId })}
                        >
                          {v.afterTask}
                        </Link>
                      ) : (
                        v.afterTask
                      )}
                    </>
                  ) : v.continuation.startsWith("main ") ? (
                    "at the start"
                  ) : (
                    "for a message"
                  )}
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
    </Paper>
  );
}
