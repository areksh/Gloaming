# 18. Ask CelesTrak's directory before the Starlink list

Date: 2026-11-26

## Status

Accepted. Narrows how the supplemental Starlink list is fetched; the breaker
(ADR-0015) and where the fetch runs (ADR-0008) are unchanged.

## Context

The fetcher asked CelesTrak for three things on every two-hourly run: the
`stations` group, the `visual` group, and the supplemental Starlink list the
trains are found in. Sec. 3 of the sourcing document already recorded that the
Starlink list is under enforcement and that a 403 "means the data has not
updated since the last successful download". What it did not follow through is
what that does to a list fetched on a fixed timer.

CelesTrak has enforced one download per update since 2026-03-26, starting with
the Active and Starlink lists. Its documentation puts it plainly: the first
request works, and a second "will return something like this (with an HTTP
403 response) until the GP data updates again". GP data updates every two
hours. Supplemental data does not: the usage policy says it "updates on
different schedules for different constellations", and gives no schedule.

So a request for the Starlink list every two hours is refused whenever the
list has not changed in those two hours, and the breaker, as it must, treats a
refusal as a reason to stop everything for two days. On 2026-11-23 that
happened at 11:51 UTC. The two-day retry met a 503 from a server that was
struggling at that moment and held for two days more, and `sats.json` went
past three days old, where the app starts calling its elements stale. The
maintainer had seen the same refusal "quite often" before. Each time, it took
the station and the whole bright catalogue with it, which are not under
enforcement and had done nothing wrong.

Publishing the two core groups when the supplemental list is refused, which
the fetcher now does, saves the one run the refusal lands in. It does nothing
about the two days after.

## Decision

Before the Starlink list, ask CelesTrak when it last changed, and ask for the
list only if that is after the fetcher last read it.

CelesTrak's usage policy offers this itself: a directory query for each data
set, `https://celestrak.org/NORAD/elements/supplemental/jsonDir.php` for this
one, with the one condition that it is not queried more than once an hour.
Checked against the live document on 2026-11-26, it is an array of objects
with exactly `FILE_NAME`, `FILE_SIZE` and `FILE_MTIME`, the last as text such
as `2026 Nov 26 17:43:31 UTC`.

- The file is found **by name** (`starlink.csv`, from the `FILE=` of the URL
  the list is fetched from), never by position.
- The list is asked for when `FILE_MTIME` is more than **five minutes** after
  `trains_read`, the time `sats.json` records the list was last read. The
  margin is there because the two times are kept by two clocks, and because
  the file can change between the directory being read and the list arriving:
  a change stamped at about the moment of the last read may be the copy that
  read took. A change that lands inside the margin waits for the next one.
- A list that has **never been read** is asked for without the directory.
- A directory that answers but **cannot be understood** is not a reason to
  ask. The list is left alone, the run is recorded as failed so that somebody
  looks, and the breaker stays closed, since nothing was refused.
- The directory goes **through the breaker** like every other request to
  CelesTrak, after the two core groups, so a refusal of it is a refusal.
- When the list is not asked for, the trains already published are carried
  forward, for at most the twelve hours they were already carried for when the
  list was refused.

## Alternatives

- **A longer interval between runs, four hours say.** It would make the
  refusal rarer and no more than that. Nothing says the list changes every
  four hours either, so a fixed interval of any length is a guess at a
  schedule CelesTrak does not publish, and one late update still costs two
  days. It would also halve how fresh the station's elements are, which were
  never the problem.
- **Asking for the Starlink list every third run.** The same guess, without
  the cost to the station, and the first thing considered. Dropped for the
  same reason once the directory was found.
- **Not tripping the breaker on a 403 from the Starlink list.** The refusal is
  documented and benign, and CelesTrak's own threshold for firewalling is
  fifty errors in two hours. But Sec. 3 is explicit that the breaker does no
  per-code handling, for the good reason that a client deciding which of a
  server's refusals to respect is the behaviour the policy exists to stop.
  With the directory there is no need to revisit that: the refusal should not
  arise.

## Consequences

- An ordinary run sends three requests to CelesTrak, the third now a
  1.5 kilobyte directory in place of a 1.8 megabyte list, and a fourth only
  when the list has changed. The directory is asked every two hours, inside
  the once-an-hour it is offered at.
- `FILE_MTIME` is not documented beyond its name. It is taken to be what
  CelesTrak's own "has not updated since your last successful download" check
  goes by. If the two ever differ, a 403 is still possible, and is handled as
  before: the core groups are published and the breaker trips. That would be
  worth an entry here.
- The directory's format is one more thing that can move. When it does, the
  runs fail visibly and the trains lapse after twelve hours while the station
  and the bright catalogue carry on. `CELESTRAK_SUPPLEMENTAL_DIRECTORY_URL=off`
  goes back to asking every run in the meantime, with the risk that carries.
- Nothing here helps a 503 on the retry itself, which is what made the freeze
  of 23 November last four days. ADR-0015 already says that clearing the flag
  by hand once the URL answers is the faster path. CelesTrak asks for fifteen
  minutes after a 503, so a retry period of two days is this project's own
  caution and could be shorter for 5xx without breaking any rule of theirs;
  that is not changed here.
- If enforcement reaches the `stations` and `visual` groups, as the policy
  says it is tightening, the same remedy exists for them: there is a directory
  query for GP data too.
