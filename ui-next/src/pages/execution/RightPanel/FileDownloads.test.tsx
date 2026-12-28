import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { FileDownloads } from "./FileDownloads";

const DOWNLOAD_URL = "https://bucket.example/conductor/wf1/f1?sig=abc";

let fileName: string | undefined;

vi.mock("plugins/fetch", () => ({
  useFetchContext: () => ({}),
  fetchWithContext: vi.fn(async (path: string) =>
    path.endsWith("/download-url")
      ? { downloadUrl: DOWNLOAD_URL }
      : { fileName },
  ),
}));

vi.mock("utils/query", () => ({ useAuthHeaders: () => ({}) }));

interface ClickedLink {
  href: string;
  download: string;
  target: string;
}

describe("FileDownloads", () => {
  let clicked: ClickedLink[];

  beforeEach(() => {
    fileName = "report.pdf";
    clicked = [];
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      clicked.push({
        href: this.href,
        download: this.download,
        target: this.target,
      });
    });
    URL.createObjectURL = vi.fn(() => "blob:report");
    URL.revokeObjectURL = vi.fn();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  const clickDownload = () => {
    render(
      <FileDownloads
        workflowId="wf1"
        output={{ result: { location: "conductor://file/f1" } }}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: /download/i }));
  };

  it("saves the fetched bytes under the file name", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => new Response("%PDF", { status: 200 })),
    );

    clickDownload();

    await waitFor(() => expect(clicked).toHaveLength(1));
    expect(clicked[0]).toEqual({
      href: "blob:report",
      download: "report.pdf",
      target: "",
    });
  });

  it("follows the link in the same page when the storage host blocks the read", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => {
        throw new TypeError("Failed to fetch");
      }),
    );

    clickDownload();

    await waitFor(() => expect(clicked).toHaveLength(1));
    expect(clicked[0]).toEqual({
      href: DOWNLOAD_URL,
      download: "",
      target: "",
    });
  });

  it("opens an unnamed file in a new tab when the storage host blocks the read", async () => {
    fileName = undefined;
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => {
        throw new TypeError("Failed to fetch");
      }),
    );

    clickDownload();

    await waitFor(() => expect(clicked).toHaveLength(1));
    expect(clicked[0].target).toBe("_blank");
  });

  it("shows an HTTP error and leaves the page alone", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => new Response("expired", { status: 403 })),
    );

    clickDownload();

    expect(
      await screen.findByText(
        "Could not download conductor://file/f1: HTTP 403",
      ),
    ).toBeInTheDocument();
    expect(clicked).toHaveLength(0);
  });
});
