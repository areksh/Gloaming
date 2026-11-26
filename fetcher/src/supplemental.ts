/**
 * When a supplemental file last changed, from CelesTrak's own directory.
 *
 * CelesTrak answers a second download of a list that has not changed since
 * the first with a 403 ("has not updated since your last successful
 * download"), and has enforced that for the Starlink list since March 2026.
 * The breaker treats any refusal as a reason to stop for two days, so asking
 * for the Starlink list on every two-hourly run - a list that changes on a
 * schedule of its own, which CelesTrak does not publish - froze every
 * satellite in `sats.json` for two days at a time.
 *
 * The usage policy names the remedy: a directory query for each data set,
 * `supplemental/jsonDir.php` for this one, which "show[s] the same
 * information as on the parent page" and is not to be queried more than once
 * an hour. Checked against the live document on 2026-11-26: an array of
 * objects with exactly `FILE_NAME`, `FILE_SIZE` and `FILE_MTIME`, the last as
 * text of the form `2026 Nov 26 17:43:31 UTC`. Fourteen files, `starlink.csv`
 * among them.
 *
 * Everything here answers null where it cannot be sure. Null means "cannot
 * tell", and the caller does not ask for the list on a guess.
 */

/** The file a supplemental query asks for: `starlink` in `...sup-gp.php?FILE=starlink`. */
export function supplementalFile(url: string): string | null {
  try {
    const file = new URL(url).searchParams.get("FILE");
    return file === null || file === "" ? null : file.toLowerCase();
  } catch {
    return null;
  }
}

const MONTHS = [
  "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
];

/** `2026 Nov 26 17:43:31 UTC`, with the day padded by a zero, a space or nothing. */
const MTIME = /^(\d{4}) ([A-Za-z]{3}) {1,2}(\d{1,2}) (\d{2}):(\d{2}):(\d{2}) UTC$/;

/**
 * When [file] last changed according to [directory], the directory's body.
 *
 * The file is found by name, never by position: a directory read by position
 * would not fail when CelesTrak adds a constellation, it would answer for the
 * wrong one. The zone has to be stated and has to be UTC, because a time in
 * an unstated zone cannot be compared with anything.
 */
export function supplementalUpdatedAt(directory: string, file: string): Date | null {
  let entries: unknown;
  try {
    entries = JSON.parse(directory);
  } catch {
    return null;
  }
  if (!Array.isArray(entries)) return null;

  const wanted = `${file.toLowerCase()}.csv`;
  const entry = entries.find(
    (candidate): candidate is { FILE_MTIME?: unknown } =>
      typeof candidate === "object" &&
      candidate !== null &&
      typeof (candidate as { FILE_NAME?: unknown }).FILE_NAME === "string" &&
      (candidate as { FILE_NAME: string }).FILE_NAME.toLowerCase() === wanted,
  );
  if (entry === undefined || typeof entry.FILE_MTIME !== "string") return null;

  const parts = MTIME.exec(entry.FILE_MTIME.trim());
  if (parts === null) return null;
  const month = MONTHS.indexOf(parts[2]!.toLowerCase());
  if (month < 0) return null;

  const [year, day, hour, minute, second] = [parts[1], parts[3], parts[4], parts[5], parts[6]].map(
    Number,
  ) as [number, number, number, number, number];
  const at = new Date(Date.UTC(year, month, day, hour, minute, second));
  // Date.UTC rolls an impossible date over into the next month rather than
  // refusing it, so the fields are read back: 31 February is not 3 March.
  const real =
    at.getUTCFullYear() === year &&
    at.getUTCMonth() === month &&
    at.getUTCDate() === day &&
    at.getUTCHours() === hour &&
    at.getUTCMinutes() === minute &&
    at.getUTCSeconds() === second;
  return real ? at : null;
}
