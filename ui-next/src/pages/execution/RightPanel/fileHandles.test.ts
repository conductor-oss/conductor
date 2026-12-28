import { describe, expect, it } from "vitest";
import { fileIdOf, findFileHandles, saveNameOf } from "./fileHandles";

describe("fileHandles", () => {
  it("finds each handle once, at any depth", () => {
    const output = {
      result: { location: "conductor://file/a", sizeBytes: 10 },
      media: [
        { location: "conductor://file/a" },
        { location: "conductor://file/b" },
      ],
      text: "not a handle",
    };
    expect(findFileHandles(output)).toEqual([
      "conductor://file/a",
      "conductor://file/b",
    ]);
  });

  it("takes the file id from a handle", () => {
    expect(fileIdOf("conductor://file/abc")).toBe("abc");
  });

  it("saves a harness file under its own name", () => {
    expect(saveNameOf("wf1@notes%2Freport.md")).toBe("report.md");
    expect(saveNameOf("t1-123.pdf")).toBe("t1-123.pdf");
  });
});
