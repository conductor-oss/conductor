import { Box, Button, Typography } from "@mui/material";
import { DownloadSimple } from "@phosphor-icons/react";
import { fetchWithContext, useFetchContext } from "plugins/fetch";
import { useMemo, useState } from "react";
import { useAuthHeaders } from "utils/query";
import { fileIdOf, findFileHandles, saveNameOf } from "./fileHandles";

const clickLink = (href: string, download?: string, newTab = false) => {
  const a = document.createElement("a");
  a.href = href;
  if (download) a.download = download;
  if (newTab) {
    a.target = "_blank";
    a.rel = "noopener";
  }
  a.click();
};

/** The fields this component reads from `GET /files/{workflowId}/{fileId}`. */
interface FileMetadata {
  fileName?: string;
}

/** The field this component reads from `GET /files/{workflowId}/{fileId}/download-url`. */
interface FileDownloadUrl {
  downloadUrl: string;
}

interface DownloadTarget {
  downloadUrl: string;
  fileName?: string;
}

/** Asks the server for the file's name and a fresh download URL. */
const fetchDownloadTarget = async (
  workflowId: string,
  fileId: string,
  fetchContext: ReturnType<typeof useFetchContext>,
  headers: ReturnType<typeof useAuthHeaders>,
): Promise<DownloadTarget> => {
  const path = `/files/${encodeURIComponent(workflowId)}/${encodeURIComponent(fileId)}`;
  const meta: FileMetadata = await fetchWithContext(path, fetchContext, {
    headers,
  });
  const { downloadUrl }: FileDownloadUrl = await fetchWithContext(
    `${path}/download-url`,
    fetchContext,
    { headers },
  );
  return { downloadUrl, fileName: meta?.fileName };
};

/** Saves the file under its name. Throws on an HTTP error. */
const saveFile = async (
  { downloadUrl, fileName }: DownloadTarget,
  fileId: string,
) => {
  // Fetching the bytes lets the browser save them under the file's name. The
  // usual network failure here is a storage host that does not allow this
  // origin; following the link then still downloads the file.
  const res = await fetch(downloadUrl).catch(() => null);
  if (!res) {
    // Follow the link instead. A named file comes back as an attachment, so the
    // browser saves it and the page stays; an unnamed one would replace the
    // page, so it opens in a new tab.
    clickLink(downloadUrl, undefined, !fileName);
    return;
  }
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const url = URL.createObjectURL(await res.blob());
  clickLink(url, saveNameOf(fileName || fileId));
  // Some browsers start the save after click() returns; keep the URL until then.
  setTimeout(() => URL.revokeObjectURL(url), 0);
};

/** The HTTP status of a failed server call, else the error message. */
const failureReason = (e: unknown) => {
  if (e && typeof e === "object") {
    const { status, message } = e as { status?: unknown; message?: unknown };
    if (status != null) return `HTTP ${status}`;
    if (message != null) return String(message);
  }
  return String(e);
};

interface FileDownloadsProps {
  workflowId?: string;
  output: unknown;
}

/**
 * A download button for each file handle in a task's output. The link is made
 * when the button is clicked, with the user's own credentials, and used at
 * once, so it neither needs a token in the browser nor goes stale.
 */
export const FileDownloads = ({ workflowId, output }: FileDownloadsProps) => {
  const handles = useMemo(() => findFileHandles(output), [output]);
  const fetchContext = useFetchContext();
  const headers = useAuthHeaders();
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  if (!workflowId || handles.length === 0) return null;

  const download = async (handle: string) => {
    const fileId = fileIdOf(handle);
    setBusy(handle);
    setError(null);
    try {
      const target = await fetchDownloadTarget(
        workflowId,
        fileId,
        fetchContext,
        headers,
      );
      await saveFile(target, fileId);
    } catch (e: unknown) {
      setError(`Could not download ${handle}: ${failureReason(e)}`);
    } finally {
      setBusy(null);
    }
  };

  return (
    <Box sx={{ px: 3, pt: 2, display: "flex", flexWrap: "wrap", gap: 1 }}>
      {handles.map((handle) => (
        <Button
          key={handle}
          size="small"
          variant="outlined"
          startIcon={<DownloadSimple />}
          disabled={busy === handle}
          onClick={() => download(handle)}
          title={handle}
        >
          {busy === handle
            ? "Downloading…"
            : `Download ${fileIdOf(handle).slice(0, 8)}`}
        </Button>
      ))}
      {error && (
        <Typography color="error" variant="body2" sx={{ width: "100%" }}>
          {error}
        </Typography>
      )}
    </Box>
  );
};
