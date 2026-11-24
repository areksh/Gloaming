/**
 * The Gloaming data Worker.
 *
 * Cron only: it fetches upstream sources on a schedule and writes derived
 * objects to R2. It is deliberately absent from the read path, where the free
 * plan's 100,000 requests/day would put a hard ceiling on the install base.
 * Devices read from the R2 custom domain through the CDN instead.
 */

import {
  notifyMaintainer,
  publishHealth,
  recordOutcome,
  reportStaleness,
  type Outcome,
} from "./health";
import { explainFailure } from "./network";
import { ensureManifest, refreshSpaceWeather, refreshUk, type Deps } from "./pipeline";

/** Which cron expression drives which source. Matches `triggers.crons`. */
const AURORAWATCH_CRON = "*/3 * * * *";
const SWPC_CRON = "*/5 * * * *";

/**
 * Every source that appears in `health.json`.
 *
 * Signing the manifest is one of them. It is not an upstream, but it fails the
 * same way and matters more: it used to run outside all of this, so a bad key
 * aborted the invocation before anything was recorded and the one channel built
 * to report a silent failure was itself silent.
 *
 * `celestrak` and `comets` are listed but have no cron here: both are fetched
 * from outside Cloudflare entirely (ADR-0008) and write their own records into
 * the same bucket, which this composes without needing to know where either
 * came from.
 */
const SOURCES = ["manifest", "swpc", "aurorawatch", "celestrak", "comets"];

/**
 * How often a failure to record is pushed, at most, between the two crons.
 * Nothing can be stored while the bucket is failing - that is the failure - so
 * the limit cannot be a latch and is read off the schedule instead.
 */
const RECORDING_ALERT_EVERY_MINUTES = 30;

/**
 * Whether this invocation is the one that reports a failure to record.
 *
 * Each cron speaks at its own minute of the hour, half an hour apart: the UK
 * cron on the hour and the SWPC cron at half past, both minutes on which both
 * crons fire. So a long R2 outage costs one push every half hour rather than
 * one every three minutes, and if one cron has also stopped firing the other
 * still reports hourly.
 */
function reportsRecordingFailure(offsetMinutes: number, scheduledTime: number): boolean {
  const minuteOfHour = Math.floor(scheduledTime / 60_000) % 60;
  return minuteOfHour === offsetMinutes;
}

interface SourceRun {
  source: string;
  outcome: Outcome;
  /** What the refresh threw, rethrown by the caller once everything has run. */
  failure: unknown;
  /** What recording the outcome threw, if it could not be recorded at all. */
  recording: unknown;
}

/**
 * Runs one source's refresh, records the outcome, and alerts on a change of
 * state.
 *
 * Alerting only on the edge into and out of failure is deliberate: a source
 * down for an hour would otherwise produce twenty identical alerts and train
 * the maintainer to ignore them.
 *
 * The failure is returned rather than thrown, so one broken source cannot stop
 * the others from running. The caller rethrows at the end, which keeps a failed
 * run showing as a failed invocation in Cloudflare's own metrics rather than
 * being quietly absorbed.
 *
 * Recording is guarded too. Every step of it reads or writes the bucket, and
 * when the bucket is what has failed it used to throw out of the invocation
 * before anybody was told; ntfy does not depend on R2, so the caller can still
 * say so.
 */
async function runSource(
  env: Env,
  deps: Deps,
  source: string,
  refresh: () => Promise<void>,
): Promise<SourceRun> {
  let outcome: Outcome;
  let failure: unknown;

  try {
    await refresh();
    outcome = { ok: true };
  } catch (error) {
    failure = error;
    // Read out rather than taken as it comes: the reason a fetch failed is
    // nested inside the error, and this is the last point at which it can
    // reach `health.json` and the maintainer's phone.
    outcome = { ok: false, error: explainFailure(error) };
  }

  try {
    const transition = await recordOutcome(env, source, outcome, deps.now());

    if (transition === "failed" && !outcome.ok) {
      await notifyMaintainer(env, deps, {
        title: `Gloaming: ${source} is failing`,
        body: outcome.error,
      });
    } else if (transition === "recovered") {
      await notifyMaintainer(env, deps, {
        title: `Gloaming: ${source} recovered`,
        body: `${source} is publishing again.`,
      });
    }

    // Composed first, then judged: a source that has simply stopped being
    // attempted is invisible to the outcome above, because there is no outcome.
    const health = await publishHealth(env, SOURCES, deps.now());
    await reportStaleness(env, deps, health);
  } catch (recording) {
    return { source, outcome, failure, recording };
  }

  return { source, outcome, failure, recording: undefined };
}

export default {
  async scheduled(controller, env, _ctx) {
    // fetch must stay bound to the global scope. Passing the bare reference
    // through loses `this` and fails at runtime with "Illegal invocation".
    const deps: Deps = { fetch: globalThis.fetch.bind(globalThis), now: () => new Date() };

    // An unrecognised schedule means the config and this switch have drifted
    // apart. Say so before doing any work rather than silently doing nothing.
    const source =
      controller.cron === AURORAWATCH_CRON
        ? { name: "aurorawatch", reportsAt: 0, refresh: () => refreshUk(env, deps) }
        : controller.cron === SWPC_CRON
          ? {
              name: "swpc",
              reportsAt: RECORDING_ALERT_EVERY_MINUTES,
              refresh: () => refreshSpaceWeather(env, deps),
            }
          : null;
    if (source === null) {
      throw new Error(`No handler for cron schedule "${controller.cron}"`);
    }

    // Cheap no-op once published, and it means the manifest repairs itself
    // within one cycle rather than needing a deploy. Tracked like a source and
    // allowed to fail on its own: the app keeps polling the endpoints it
    // already holds, so an unsigned manifest is survivable for a cycle while a
    // grid nobody refreshed is not.
    //
    // Stamped from the scheduled time rather than the clock: both crons fire
    // in the same minute, and that is the one time they share, so two that
    // both republish a changed manifest write the same bytes.
    const scheduled = () => new Date(controller.scheduledTime);
    const runs = [
      await runSource(env, deps, "manifest", () => ensureManifest(env, scheduled)),
      await runSource(env, deps, source.name, source.refresh),
    ];

    const unrecorded = runs.filter((run) => run.recording !== undefined);
    if (
      unrecorded.length > 0 &&
      reportsRecordingFailure(source.reportsAt, controller.scheduledTime)
    ) {
      await notifyMaintainer(env, deps, {
        title: "Gloaming: health could not be recorded",
        body: unrecorded
          .map(
            (run) =>
              `${run.source}: ${run.outcome.ok ? "ran" : `failed (${run.outcome.error})`}, ` +
              `and recording it failed: ${explainFailure(run.recording)}`,
          )
          .join("\n"),
      });
    }

    const failures = runs
      .flatMap((run) => [run.failure, run.recording])
      .filter((failure) => failure !== undefined);
    if (failures.length > 0) {
      throw failures[0];
    }
  },
} satisfies ExportedHandler<Env>;
