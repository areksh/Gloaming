/**
 * Health tracking and developer alerting.
 *
 * A cron Worker that fails silently is how an IP ends up firewalled, and both
 * SWPC and AuroraWatch can fail quietly from day one. The CelesTrak circuit
 * breaker in Phase 3 is required to "report to a human", which presumes a
 * channel to one, so that channel is built here rather than alongside the
 * breaker itself.
 *
 * Two complementary halves:
 *
 * - `health.json` in R2, a pull channel that is useful for debugging whenever
 *   anyone thinks to look.
 * - A maintainer-only ntfy topic, a push channel for the times nobody is
 *   looking. It reaches exactly one phone, the maintainer's, and is unrelated
 *   to how users are notified - the app has no push of any kind.
 *
 * Alerts fire on the *edge* into failure and back out of it. A source down for
 * an hour would otherwise produce twenty identical alerts and train the
 * maintainer to ignore them.
 */

import {
  HEALTH_SCHEMA,
  type Health,
  type SourceHealth,
  type Transition,
} from "./contracts";
import type { Deps } from "./pipeline";
import { CACHE_CONTROL, publish } from "./storage";

// Re-exported so existing callers are unaffected by the shapes moving out.
export { HEALTH_SCHEMA };
export type { Health, SourceHealth, Transition } from "./contracts";

export type Outcome = { ok: true } | { ok: false; error: string };

const healthKey = (source: string) => `internal/health/${source}.json`;

/**
 * How long a source may go without a success before its record stops being
 * worth believing.
 *
 * Generously above each source's real cadence, because the point is to catch a
 * source that has *stopped*, not to complain about one that ran late. SWPC and
 * AuroraWatch are minutes apart, so an hour is many missed cycles; CelesTrak is
 * fetched two-hourly from another host entirely, so it gets far longer.
 *
 * A source with no entry here is never called stale. That is the safe default:
 * a new source should not start alarming before anyone has decided what its
 * cadence even is.
 */
const STALE_AFTER_MILLIS: Record<string, number> = {
  manifest: 60 * 60 * 1000,
  swpc: 60 * 60 * 1000,
  aurorawatch: 60 * 60 * 1000,
  celestrak: 6 * 60 * 60 * 1000,
  // Twice daily, and the run skips without recording anything while the
  // published document is fresh - so this entry is the only thing that can
  // tell a comet source that stopped from one in perfect order. Three missed
  // cycles, not one, so a single skipped run cannot cry wolf.
  comets: 36 * 60 * 60 * 1000,
};

/**
 * Whether [state] is too old to believe at [now].
 *
 * Only ever applied to a source whose last attempt published, fully or
 * degraded. One that is already failing keeps that label, which says strictly
 * more: "failing" names a cause, and "stale" is what you say when there is no
 * cause because nothing has run.
 */
function isStale(state: SourceHealth, now: Date): boolean {
  const published = state.state === "ok" || state.state === "degraded";
  if (!published || state.last_success === null) {
    return false;
  }
  const limit = STALE_AFTER_MILLIS[state.source];
  if (limit === undefined) {
    return false;
  }
  const age = now.getTime() - Date.parse(state.last_success);
  return Number.isFinite(age) && age > limit;
}

export async function readHealth(env: Env, source: string): Promise<SourceHealth | null> {
  const stored = await env.DATA.get(healthKey(source));
  if (stored === null) {
    return null;
  }
  return JSON.parse(await stored.text()) as SourceHealth;
}

/**
 * Records one run's outcome and reports whether the source changed state.
 *
 * A source failing on its first ever run counts as a transition into failure:
 * it has no prior success to fall back on, which is exactly the case worth
 * hearing about.
 */
export async function recordOutcome(
  env: Env,
  source: string,
  outcome: Outcome,
  now: Date,
): Promise<Transition> {
  const previous = await readHealth(env, source);
  const wasFailing = previous?.state === "failing";

  const next: SourceHealth = outcome.ok
    ? {
        source,
        state: "ok",
        last_success: now.toISOString(),
        // Kept rather than wiped: the last failure is what someone debugging a
        // flapping source needs to see.
        last_error: previous?.last_error ?? null,
        last_error_at: previous?.last_error_at ?? null,
        consecutive_failures: 0,
      }
    : {
        source,
        state: "failing",
        last_success: previous?.last_success ?? null,
        last_error: outcome.error,
        last_error_at: now.toISOString(),
        consecutive_failures: (previous?.consecutive_failures ?? 0) + 1,
      };

  await env.DATA.put(healthKey(source), JSON.stringify(next));

  if (outcome.ok) {
    return wasFailing ? "recovered" : "none";
  }
  return wasFailing ? "none" : "failed";
}

export async function composeHealth(env: Env, sources: string[], now: Date): Promise<Health> {
  const entries = await Promise.all(
    sources.map(async (source) => [source, await readHealth(env, source)] as const),
  );

  const health: Health = { schema: HEALTH_SCHEMA, generated: now.toISOString(), sources: {} };
  for (const [source, state] of entries) {
    if (state === null) {
      continue;
    }
    // Overlaid on the composed document, never written back to the partial:
    // that record is the log of attempts, and the last attempt did succeed.
    health.sources[source] = isStale(state, now) ? { ...state, state: "stale" } : state;
  }
  return health;
}

/** Which sources a staleness alert has already gone out for. */
const STALE_LATCH_KEY = "internal/health/stale.json";

async function readStaleLatch(env: Env): Promise<string[]> {
  const stored = await env.DATA.get(STALE_LATCH_KEY);
  if (stored === null) {
    return [];
  }
  try {
    const parsed = JSON.parse(await stored.text()) as { sources?: unknown };
    return Array.isArray(parsed.sources) ? parsed.sources.filter((s) => typeof s === "string") : [];
  } catch {
    // A corrupt latch means at worst one repeated alert, which is far better
    // than throwing here and taking the whole invocation down with it.
    return [];
  }
}

/**
 * Alerts on a source that has stopped reporting, and on its return.
 *
 * Separate from [recordOutcome]'s transitions because it catches the opposite
 * failure. That one fires when a source is *attempted* and fails; this one
 * fires when a source is not attempted at all, which is what happened when the
 * SWPC cron stopped on 2026-08-25 and the record went on saying `ok` for hours.
 *
 * Recovery has to come from here too. A source that merely stopped was never
 * marked failing, so it never transitions back through [recordOutcome] and
 * nothing else would ever say it had returned.
 *
 * Only sources present in [health] are considered, so the latch is never
 * disturbed for a source this invocation knows nothing about.
 *
 * The latch records what the maintainer has been *told*, not what was noticed
 * here, so a push ntfy never accepted leaves the source unlatched and the alert
 * is made again next cycle. Latching an alert nobody received is worse than not
 * alerting at all: on 2026-08-29 the recovery push was lost, the latch cleared
 * regardless, and the last word on swpc stayed "stopped reporting" for the six
 * hours after it had come back.
 */
export async function reportStaleness(env: Env, deps: Deps, health: Health): Promise<void> {
  const known = Object.keys(health.sources);
  const nowStale = known.filter((source) => health.sources[source]?.state === "stale");

  const latch = await readStaleLatch(env);
  const previously = latch.filter((source) => known.includes(source));

  const started = nowStale.filter((source) => !previously.includes(source));
  // Back and well is a recovery. Back and failing, or degraded, is not: it is
  // released from the latch without a word, because the source's own failing
  // or degraded alert says what it is doing now and announces the recovery
  // when there is one. Saying "recovered" here as well used to land in the
  // same invocation as "is failing".
  const ended = previously.filter((source) => health.sources[source]?.state === "ok");
  const handedOver = previously.filter((source) => {
    const state = health.sources[source]?.state;
    return state === "failing" || state === "degraded";
  });

  const announced: string[] = [];
  for (const source of started) {
    const last = health.sources[source]?.last_success ?? "never";
    const delivered = await notifyMaintainer(env, deps, {
      title: `Gloaming: ${source} has stopped reporting`,
      body:
        `No successful run since ${last}. Nothing is failing - nothing is being ` +
        `attempted, so check that its schedule is still firing.`,
    });
    if (delivered) {
      announced.push(source);
    }
  }

  const cleared: string[] = [];
  for (const source of ended) {
    const delivered = await notifyMaintainer(env, deps, {
      title: `Gloaming: ${source} recovered`,
      body: `${source} is reporting again.`,
    });
    if (delivered) {
      cleared.push(source);
    }
  }

  // Nothing delivered means nothing to remember: leaving the latch as it stands
  // is what makes the next cycle try again.
  if (announced.length > 0 || cleared.length > 0 || handedOver.length > 0) {
    const kept = latch.filter((source) => !known.includes(source));
    const held = previously.filter(
      (source) => !cleared.includes(source) && !handedOver.includes(source),
    );
    await env.DATA.put(
      STALE_LATCH_KEY,
      JSON.stringify({ sources: [...kept, ...held, ...announced] }),
    );
  }
}

/**
 * Where the maintainer's having been told a source is failing is kept.
 *
 * One object per source rather than one list, because the fetcher keeps the
 * same record for its own sources from another machine, and a shared list
 * rewritten by two writers would lose one's update to the other's.
 */
const failingLatchKey = (source: string) => `internal/alerted/${source}.json`;

/**
 * Alerts on a source going into failure and coming back out of it, until the
 * alert is accepted.
 *
 * The same rule as [reportStaleness]: the latch records what the maintainer
 * has been *told*, so an alert ntfy refused leaves it as it was and the alert
 * is made again on the next run. It used to be sent only on the transition
 * into failure, with the answer ignored, so a 429 at that moment lost it for
 * good and a source could fail for days unannounced. Still once per episode
 * when ntfy accepts it, so a source down for an hour does not produce twenty
 * identical alerts.
 *
 * A recovery is only announced for a failure that was: if the maintainer
 * never heard that a source was failing, there is nothing to take back.
 */
export async function reportFailure(
  env: Env,
  deps: Deps,
  source: string,
  outcome: Outcome,
): Promise<void> {
  const told = (await env.DATA.get(failingLatchKey(source))) !== null;

  if (!outcome.ok && !told) {
    const delivered = await notifyMaintainer(env, deps, {
      title: `Gloaming: ${source} is failing`,
      body: outcome.error,
    });
    if (delivered) {
      await env.DATA.put(
        failingLatchKey(source),
        JSON.stringify({ source, told_at: deps.now().toISOString() }),
      );
    }
  } else if (outcome.ok && told) {
    const delivered = await notifyMaintainer(env, deps, {
      title: `Gloaming: ${source} recovered`,
      body: `${source} is publishing again.`,
    });
    if (delivered) {
      await env.DATA.delete(failingLatchKey(source));
    }
  }
}

/**
 * Forgets that the maintainer was told [source] is failing, so the next
 * failure is announced as a new one.
 *
 * For a latch left behind by an episode that has ended, whose recovery ntfy
 * never accepted: kept, it would say the maintainer already knew about a
 * failure that began after it.
 */
export async function forgetFailureAlert(env: Env, source: string): Promise<void> {
  await env.DATA.delete(failingLatchKey(source));
}

/** Publishes the composed health document for anyone debugging from outside. */
export async function publishHealth(env: Env, sources: string[], now: Date): Promise<Health> {
  const health = await composeHealth(env, sources, now);
  await publish(env.DATA, "v1/health.json", JSON.stringify(health), {
    cacheControl: CACHE_CONTROL["health.json"],
    contentType: "application/json",
  });
  return health;
}

/**
 * How long a push may take. A push cut off by it counts as refused, so a
 * latched alert is made again on the next run.
 */
const NTFY_TIMEOUT_MILLIS = 10_000;

/**
 * Posts one alert to the maintainer's ntfy topic, and reports whether it landed.
 *
 * Never throws. The alert exists so a human finds out about a problem; if the
 * alerting channel is itself unreachable, that must not fail the refresh that
 * prompted it. `health.json` still records the truth for anyone who looks.
 *
 * The return value is for callers that remember having alerted. A refusal is as
 * silent as an outage - ntfy answers 429 to a rate-limited topic, and the shared
 * egress address the Worker leaves from is not the maintainer's alone - so the
 * status has to be read rather than assumed.
 *
 * No topic configured means alerting is switched off rather than broken, which
 * counts as delivered: there is nothing to try again.
 */
export async function notifyMaintainer(
  env: Env,
  deps: Deps,
  note: { title: string; body: string },
): Promise<boolean> {
  // Unset as well as empty. The topic is a secret, so it is simply absent
  // wherever nobody has set it, and "undefined" spliced into the URL is a
  // public topic of that name on ntfy.sh.
  if (!env.NTFY_TOPIC) {
    return true;
  }

  try {
    const response = await deps.fetch(`${env.NTFY_BASE_URL}/${env.NTFY_TOPIC}`, {
      method: "POST",
      headers: { Title: note.title },
      body: note.body,
      signal: AbortSignal.timeout(NTFY_TIMEOUT_MILLIS),
    });
    return response.ok;
  } catch {
    // Deliberately swallowed; see the note above.
    return false;
  }
}
