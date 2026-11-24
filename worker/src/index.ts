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
 */
async function runSource(
  env: Env,
  deps: Deps,
  source: string,
  refresh: () => Promise<void>,
): Promise<unknown | undefined> {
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

  return failure;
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
        ? { name: "aurorawatch", refresh: () => refreshUk(env, deps) }
        : controller.cron === SWPC_CRON
          ? { name: "swpc", refresh: () => refreshSpaceWeather(env, deps) }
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
    const failures = [
      await runSource(env, deps, "manifest", () => ensureManifest(env, scheduled)),
      await runSource(env, deps, source.name, source.refresh),
    ].filter((failure) => failure !== undefined);

    if (failures.length > 0) {
      throw failures[0];
    }
  },
} satisfies ExportedHandler<Env>;
