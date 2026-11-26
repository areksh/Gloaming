/**
 * The Gloaming data Worker.
 *
 * Cron only: it fetches upstream sources on a schedule and writes derived
 * objects to R2. It is deliberately absent from the read path, where the free
 * plan's 100,000 requests/day would put a hard ceiling on the install base.
 * Devices read from the R2 custom domain through the CDN instead.
 */

import {
  forgetFailureAlert,
  notifyMaintainer,
  publishHealth,
  readHealth,
  recordOutcome,
  reportFailure,
  reportStaleness,
  type Outcome,
} from "./health";
import { AURORAWATCH_CRON, SWPC_CRON } from "./crons";
import { explainFailure } from "./network";
import { ensureManifest, refreshSpaceWeather, refreshUk, type Deps } from "./pipeline";

/**
 * The source an unrecognised schedule is recorded against. Not an upstream:
 * it is the agreement between `triggers.crons` and the switch below.
 */
const SCHEDULE_SOURCE = "schedule";

/**
 * How long without an unrecognised schedule before `schedule` counts as fixed.
 *
 * A recognised cron cannot clear it at once. The likeliest drift is a trigger
 * added without a handler while the others go on firing, and clearing it on
 * every recognised run would alternate "failing" and "recovered" with each
 * firing of the unknown one, a push each time. A day covers any schedule that
 * fires at least daily; a rarer one alerts again each time it fires, which is
 * a reminder rather than noise.
 */
const SCHEDULE_CLEARS_AFTER_MILLIS = 24 * 60 * 60 * 1000;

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
 *
 * `schedule` appears only once a cron has fired that nothing here handles.
 */
const SOURCES = ["manifest", "swpc", "aurorawatch", "celestrak", "comets", SCHEDULE_SOURCE];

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
 * the maintainer to ignore them. The edge is the one the maintainer was told
 * about, so an alert ntfy refused is made again next run - see
 * [reportFailure].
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
    await recordOutcome(env, source, outcome, deps.now());
    await reportFailure(env, deps, source, outcome);

    // Composed first, then judged: a source that has simply stopped being
    // attempted is invisible to the outcome above, because there is no outcome.
    const health = await publishHealth(env, SOURCES, deps.now());
    await reportStaleness(env, deps, health);
  } catch (recording) {
    return { source, outcome, failure, recording };
  }

  return { source, outcome, failure, recording: undefined };
}

/**
 * Marks `schedule` recovered once a recognised cron runs a day after the last
 * unrecognised one, and goes on saying so until ntfy accepts it. See
 * [SCHEDULE_CLEARS_AFTER_MILLIS].
 *
 * Every other source says it has recovered on its next successful run, and
 * says it again on each later one until the push is accepted. This one has no
 * runs of its own: once its record is ok, nothing would ever run for it again,
 * so a recovery ntfy refused would never be repeated and the latch saying the
 * maintainer had been told of a failure would stay for good. So while the
 * record is ok, each recognised cron offers the recovery again; [reportFailure]
 * sends it only while that latch is there, and clears it once it is accepted.
 */
async function clearSchedule(env: Env, deps: Deps, scheduledTime: number): Promise<void> {
  const record = await readHealth(env, SCHEDULE_SOURCE).catch(() => null);
  if (record === null) return;
  if (record.state !== "failing") {
    // Never thrown: a push or a read that fails here is tried again next run.
    await reportFailure(env, deps, SCHEDULE_SOURCE, { ok: true }).catch(() => {});
    return;
  }
  if (record.last_error_at === null) return;
  if (scheduledTime - Date.parse(record.last_error_at) < SCHEDULE_CLEARS_AFTER_MILLIS) return;
  await runSource(env, deps, SCHEDULE_SOURCE, async () => {});
}

export default {
  async scheduled(controller, env, _ctx) {
    // fetch must stay bound to the global scope. Passing the bare reference
    // through loses `this` and fails at runtime with "Illegal invocation".
    const deps: Deps = { fetch: globalThis.fetch.bind(globalThis), now: () => new Date() };

    // An unrecognised schedule means the config and this switch have drifted
    // apart. Say so before doing any work rather than silently doing nothing -
    // and say it where it will be seen: it used to throw before anything was
    // recorded, which looked exactly like a schedule that never fired.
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
      const unknown = new Error(
        `No handler for cron schedule "${controller.cron}": triggers.crons in ` +
          `wrangler.jsonc and the switch in index.ts have drifted apart`,
      );
      // A schedule recorded as recovered that fails again is a new failure.
      // If ntfy never accepted the recovery, the latch from the last one is
      // still there and would say the maintainer already knows; it does not
      // know about this one.
      const before = await readHealth(env, SCHEDULE_SOURCE).catch(() => null);
      if (before?.state === "ok") {
        await forgetFailureAlert(env, SCHEDULE_SOURCE).catch(() => {});
      }
      await runSource(env, deps, SCHEDULE_SOURCE, async () => {
        throw unknown;
      });
      throw unknown;
    }
    await clearSchedule(env, deps, controller.scheduledTime);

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
