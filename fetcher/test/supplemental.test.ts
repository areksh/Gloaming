import { describe, expect, it } from "vitest";
import { supplementalFile, supplementalUpdatedAt } from "../src/supplemental";

/**
 * CelesTrak's directory of supplemental files, as it answered on 2026-11-26:
 * an array of three-keyed objects, with the time as text ending in "UTC".
 */
const DIRECTORY = JSON.stringify([
  { FILE_NAME: "ast.csv", FILE_SIZE: 2323, FILE_MTIME: "2026 Nov 26 18:16:09 UTC" },
  { FILE_NAME: "oneweb.csv", FILE_SIZE: 103272, FILE_MTIME: "2026 Nov 26 18:17:35 UTC" },
  { FILE_NAME: "starlink.csv", FILE_SIZE: 1810519, FILE_MTIME: "2026 Nov 26 17:43:31 UTC" },
]);

describe("supplementalFile", () => {
  it("is the FILE the query asks for", () => {
    expect(
      supplementalFile(
        "https://celestrak.org/NORAD/elements/supplemental/sup-gp.php?FILE=starlink&FORMAT=csv",
      ),
    ).toBe("starlink");
  });

  it("is null for a URL that names no file", () => {
    expect(supplementalFile("https://celestrak.org/NORAD/elements/gp.php?GROUP=visual")).toBeNull();
    expect(supplementalFile("not a url")).toBeNull();
  });
});

describe("supplementalUpdatedAt", () => {
  it("reads when the named file last changed", () => {
    expect(supplementalUpdatedAt(DIRECTORY, "starlink")?.toISOString()).toBe(
      "2026-11-26T17:43:31.000Z",
    );
  });

  /**
   * By name, never by position: read by position, a reordered directory would
   * not fail, it would answer for another constellation's file.
   */
  it("finds the file by its name wherever it is listed", () => {
    const reordered = JSON.stringify(JSON.parse(DIRECTORY).reverse());
    expect(supplementalUpdatedAt(reordered, "starlink")?.toISOString()).toBe(
      "2026-11-26T17:43:31.000Z",
    );
    expect(supplementalUpdatedAt(DIRECTORY, "oneweb")?.toISOString()).toBe(
      "2026-11-26T18:17:35.000Z",
    );
  });

  it("reads a day of one digit however it is padded", () => {
    for (const day of ["2026 Dec 6 01:02:03 UTC", "2026 Dec 06 01:02:03 UTC", "2026 Dec  6 01:02:03 UTC"]) {
      const directory = JSON.stringify([{ FILE_NAME: "starlink.csv", FILE_MTIME: day }]);
      expect(supplementalUpdatedAt(directory, "starlink")?.toISOString()).toBe(
        "2026-12-06T01:02:03.000Z",
      );
    }
  });

  /**
   * Null is "cannot tell", and the caller does not ask for the list on a
   * guess: a time in an unstated zone, or one that is not a time, tells it
   * nothing it can compare.
   */
  it("is null rather than a guess for anything it cannot be sure of", () => {
    const entry = (mtime: unknown) => JSON.stringify([{ FILE_NAME: "starlink.csv", FILE_MTIME: mtime }]);
    expect(supplementalUpdatedAt("<html>busy</html>", "starlink")).toBeNull();
    expect(supplementalUpdatedAt("{}", "starlink")).toBeNull();
    expect(supplementalUpdatedAt("[]", "starlink")).toBeNull();
    expect(supplementalUpdatedAt(DIRECTORY, "kuiper")).toBeNull();
    expect(supplementalUpdatedAt(entry("2026 Nov 26 17:43:31"), "starlink")).toBeNull();
    expect(supplementalUpdatedAt(entry("2026 Nov 26 17:43:31 EST"), "starlink")).toBeNull();
    expect(supplementalUpdatedAt(entry("2026 Nvm 26 17:43:31 UTC"), "starlink")).toBeNull();
    expect(supplementalUpdatedAt(entry("2026 Feb 31 17:43:31 UTC"), "starlink")).toBeNull();
    expect(supplementalUpdatedAt(entry(1795391011), "starlink")).toBeNull();
    expect(supplementalUpdatedAt(entry(null), "starlink")).toBeNull();
  });
});
