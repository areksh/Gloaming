/**
 * Composition of `status.json`, the small latency-critical document every
 * device polls.
 *
 * Two crons contribute on different cadences - AuroraWatch every 3 minutes,
 * SWPC every 5 - so neither may write the whole document. Each stores its own
 * partial and this module composes them, which is what stops the faster cron
 * republishing a stale copy of the other's fields.
 */

export const STATUS_SCHEMA = 1;

export type Activity = "unknown" | "none" | "low" | "moderate" | "high";

/**
 * Peak-probability boundaries for the coarse activity flag.
 *
 * Provisional. These decide only whether a device bothers to fetch the grid,
 * not whether anyone is alerted, so being approximately right is enough for
 * now; the alerting thresholds are a separate calibration exercise against real
 * observations. `max_probability` is published alongside so a device can apply
 * its own cut without a schema change.
 */
const ACTIVITY_THRESHOLDS: ReadonlyArray<readonly [number, Activity]> = [
  [60, "high"],
  [30, "moderate"],
  [10, "low"],
];

export interface SpacePartial {
  /** When this Worker last fetched the grid successfully. */
  updated: string;
  observationTime: string;
  /**
   * When this Worker first saw the grid at [observationTime] and
   * [forecastTime]. Absent from a partial written before it existed. Advances
   * whenever either time moves, or either is missing, so its age is how long
   * SWPC's grid has stood still.
   */
  observationSince?: string;
  forecastTime: string;
  ovalEtag: string | null;
  maxProbability: number;
  kp: { value: number; time: string } | null;
  solarWind: { bz: number; bt: number; speed: number | null; time: string } | null;
}

export interface UkPartial {
  /** AuroraWatch UK's own time for the status. */
  updated: string;
  status: string;
  siteId: string;
  /**
   * When this Worker last fetched it successfully. Absent from a partial
   * written before it existed, which is then judged by [updated] instead.
   */
  fetched?: string;
}

/**
 * How long the UK level may go without a successful fetch before it is left
 * out of `status.json`.
 *
 * A partial is only replaced by a run that succeeds, so without a limit the last
 * level before an outage is republished for as long as the outage lasts - and a
 * stuck "red" raises every UK install's probability and alerts them for all of
 * it. Thirty minutes is ten missed three-minute cycles, so a run or two lost to
 * a blip changes nothing, while a level older than that no longer says what the
 * magnetometers see now. Left out, the app has no UK reading and falls back to
 * the global grid, which is exactly what it does outside the UK.
 */
export const UK_PARTIAL_EXPIRES_MILLIS = 30 * 60 * 1000;

/**
 * How old AuroraWatch's own time for the level may be before the level is left
 * out, however recently it was fetched.
 *
 * AuroraWatch can go on answering 200 with a status whose time has stopped
 * advancing, and the fetch limit above cannot see that: fetched every three
 * minutes, a "red" that is no longer being worked out looks fresh for ever.
 * AuroraWatch recomputes its status every few minutes, so an hour is far
 * beyond any routine gap between two of its updates, or a late one on their
 * side, and still well inside the time a stuck alert would do harm. It is
 * measured against the Worker's own clock, the same `now` the other limits
 * use; an hour also swallows any likely difference between AuroraWatch's clock
 * and ours.
 */
export const UK_READING_EXPIRES_MILLIS = 60 * 60 * 1000;

/**
 * How long the space-weather fields may go without a successful fetch, or
 * without the grid's observation or forecast time moving, before they are left
 * out.
 *
 * An hour: twelve missed five-minute cycles, and the same hour after which the
 * Worker's own staleness alert calls the source stopped. Left out, the document
 * says `global_activity: "unknown"` with every space-weather field null, which
 * the app reads as "the server could not say" - never as quiet.
 */
export const SPACE_PARTIAL_EXPIRES_MILLIS = 60 * 60 * 1000;

/** Whether [stamp] is a readable time no more than [limit] before [now]. */
function within(stamp: string | undefined, now: string, limit: number): boolean {
  if (stamp === undefined) {
    return true;
  }
  const age = Date.parse(now) - Date.parse(stamp);
  return Number.isFinite(age) && age <= limit;
}

/**
 * The UK partial, or null once it is too old to repeat: either nothing has
 * fetched it for half an hour, or AuroraWatch's own time for it is over an
 * hour old.
 *
 * An own time that cannot be read - the parser stores an empty string when the
 * document has none - says nothing about the level's age, so the fetch time
 * alone decides, and a level fetched moments ago is kept.
 */
function liveUk(uk: UkPartial | null, now: string): UkPartial | null {
  if (uk === null) {
    return null;
  }
  const fetched = within(uk.fetched ?? uk.updated, now, UK_PARTIAL_EXPIRES_MILLIS);
  const readable = Number.isFinite(Date.parse(uk.updated));
  const current = !readable || within(uk.updated, now, UK_READING_EXPIRES_MILLIS);
  return fetched && current ? uk : null;
}

/**
 * The space partial, or null once it is too old to repeat: either nothing has
 * fetched it for an hour, or SWPC has gone on serving one grid, the same
 * observation and forecast times, for that long.
 */
function liveSpace(space: SpacePartial | null, now: string): SpacePartial | null {
  if (space === null) {
    return null;
  }
  const fetched = within(space.updated, now, SPACE_PARTIAL_EXPIRES_MILLIS);
  const moving = within(space.observationSince, now, SPACE_PARTIAL_EXPIRES_MILLIS);
  return fetched && moving ? space : null;
}

export interface Status {
  schema: number;
  generated: string;
  global_activity: Activity;
  max_probability: number | null;
  oval_etag: string | null;
  oval_observed: string | null;
  oval_forecast: string | null;
  space_updated: string | null;
  kp: { value: number; time: string } | null;
  solar_wind: { bz: number; bt: number; speed: number | null; time: string } | null;
  aurorawatch: { status: string; updated: string; site_id: string } | null;
}

/** The strongest cell anywhere on the globe, which drives the activity flag. */
export function maxProbability(packed: Uint8Array): number {
  let peak = 0;
  for (const cell of packed) {
    if (cell > peak) {
      peak = cell;
    }
  }
  return peak;
}

export function activityFor(peak: number): Activity {
  for (const [floor, activity] of ACTIVITY_THRESHOLDS) {
    if (peak >= floor) {
      return activity;
    }
  }
  return "none";
}

/**
 * Composes the published document from the two partials.
 *
 * An expired partial is composed exactly as a missing one, which is the form
 * every installed app already handles: see [UK_PARTIAL_EXPIRES_MILLIS],
 * [UK_READING_EXPIRES_MILLIS] and [SPACE_PARTIAL_EXPIRES_MILLIS].
 */
export function composeStatus(input: {
  space: SpacePartial | null;
  uk: UkPartial | null;
  now: string;
}): Status {
  const { now } = input;
  const space = liveSpace(input.space, now);
  const uk = liveUk(input.uk, now);

  return {
    schema: STATUS_SCHEMA,
    generated: now,
    // Without a grid there is no basis for claiming any activity level, and
    // "none" would wrongly tell devices there is nothing worth fetching.
    global_activity: space === null ? "unknown" : activityFor(space.maxProbability),
    max_probability: space?.maxProbability ?? null,
    oval_etag: space?.ovalEtag ?? null,
    oval_observed: space?.observationTime ?? null,
    oval_forecast: space?.forecastTime ?? null,
    space_updated: space?.updated ?? null,
    kp: space?.kp ?? null,
    solar_wind: space?.solarWind ?? null,
    aurorawatch:
      uk === null ? null : { status: uk.status, updated: uk.updated, site_id: uk.siteId },
  };
}
