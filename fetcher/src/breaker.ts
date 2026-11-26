import { notifyMaintainer, type Alerting } from "./health";
import { explainFailure, fetchOrExplain } from "../../worker/src/network";
import { runMillisLeft, upstreamMillisLeft, upstreamSignal } from "./budget";
import type { ObjectStore } from "./store";

/**
 * The CelesTrak circuit breaker, moved to wherever the fetching now happens.
 *
 * CelesTrak's usage policy makes stopping on any non-200 its single most
 * important requirement, and Kelso states it is what keeps an IP off the
 * firewall. The state stays in R2 at the same key the Worker used, so the
 * documented manual reset is unchanged and the flag is visible from both
 * sides.
 *
 * **A human gets two days to reset it by hand.** They are meant to find out
 * why the response was not a 200 before another request leaves, but a trip
 * that nobody gets to - a 503 on an evening nobody is watching - should not
 * leave elements frozen indefinitely. So two days after a trip one request is
 * let through: a 200 clears the flag, and anything else - a refusal, or no
 * answer at all - holds it for another two days. Never sooner, and never more
 * than one request per two days, which is still nothing like the retrying the
 * policy warns about. `sats.json` keeps serving its last good copy meanwhile,
 * and elements stay usable for days.
 *
 * Every step of that is pushed to the maintainer: the trip, the attempt going
 * out, what it got, and a reset by hand when the next run finds one. A request
 * nobody approved should never leave unannounced.
 */
export interface BreakerState {
  source: string;
  status: number;
  url: string;
  note: string;
  tripped_at: string;
  /**
   * When an automatic attempt last went out. Written before the request leaves,
   * so a run killed while it is in flight still counts as the attempt. An
   * attempt that gets no answer waits two days like a refusal, but no response
   * arrived to replace the trip, so the trip stands and this restarts the
   * clock; a 200 deletes the flag, and a refusal replaces it.
   */
  attempted_at?: string;
}

export class BreakerTrippedError extends Error {
  constructor(readonly state: BreakerState) {
    super(
      `${state.source} breaker tripped at ${state.tripped_at}: HTTP ${state.status} from ` +
        `${state.url} (${state.note}). Tries again at ${clearsAt(state).toISOString()}, ` +
        `or reset now with: wrangler r2 object delete ` +
        `gloaming-data/${breakerKey(state.source)} --remote`,
    );
    this.name = "BreakerTrippedError";
  }
}

export const breakerKey = (source: string) => `internal/breaker/${source}.json`;

/** How long a trip holds before one request is let through again. */
const CLEARS_AFTER_MILLIS = 2 * 24 * 60 * 60 * 1000;

/** When a trip stops holding, if nobody has cleared it by hand first. */
const clearsAt = (state: BreakerState): Date =>
  new Date(Date.parse(state.attempted_at ?? state.tripped_at) + CLEARS_AFTER_MILLIS);

const holds = (state: BreakerState, now: Date): boolean =>
  now.getTime() < clearsAt(state).getTime();

/**
 * The fetcher's own copy of the trip it last knew to be in force.
 *
 * A manual reset is a `wrangler` delete of the flag, which the fetcher never
 * sees happen. The flag gone while this remains is how the next run tells a
 * reset by hand from a breaker that was never tripped. Under a prefix of its
 * own, so that deleting the flag never takes this with it.
 */
const knownKey = (source: string) => `internal/breaker-known/${source}.json`;

async function record(store: ObjectStore, state: BreakerState): Promise<void> {
  const body = JSON.stringify(state);
  await store.put(breakerKey(state.source), body, { contentType: "application/json" });
  await store.put(knownKey(state.source), body, { contentType: "application/json" });
}

/**
 * How many times a trip's flag is offered to R2 before the run gives up on it.
 *
 * A trip that is never stored is no trip: the next run finds no flag and asks
 * again, which is the one thing the breaker exists to prevent. Each attempt
 * has R2's ten seconds, with the client's own retries inside them, so three
 * cover a slow write or two without waiting on anything; they are made at
 * once, and only while the run has time left, since `budget.ts` keeps the end
 * of the run for recording what happened.
 */
const TRIP_WRITE_ATTEMPTS = 3;

/** Writes a trip's flag, trying again at once when R2 fails it. */
async function writeTripFlag(store: ObjectStore, state: BreakerState): Promise<void> {
  const body = JSON.stringify(state);
  let failure: unknown;
  for (let attempt = 1; attempt <= TRIP_WRITE_ATTEMPTS; attempt++) {
    if (attempt > 1 && runMillisLeft() <= 0) break;
    try {
      await store.put(breakerKey(state.source), body, { contentType: "application/json" });
      return;
    } catch (error) {
      failure = error;
    }
  }
  throw failure;
}

const resetCommand = (source: string) =>
  `wrangler r2 object delete gloaming-data/${breakerKey(source)} --remote`;

const waitsUntil = (state: BreakerState) =>
  `No further queries until ${clearsAt(state).toISOString()}, when one is tried ` +
  `again, unless this is cleared by hand first:\n${resetCommand(state.source)}`;

/** What each documented code means, so an alert is actionable at 3am. */
function explain(status: number): string {
  if (status === 301) {
    return "a wrong domain or a legacy query still being redirected; the redirects will stop being honoured";
  }
  if (status === 403) {
    return "the data has not updated since the last successful download";
  }
  if (status === 404) {
    return "an old URL that no longer exists";
  }
  if (status >= 500) {
    return "the server is struggling and queries must cease immediately";
  }
  return "an undocumented response code";
}

export async function readBreaker(
  store: ObjectStore,
  source: string,
): Promise<BreakerState | null> {
  const stored = await store.get(breakerKey(source));
  return stored === null ? null : (JSON.parse(stored) as BreakerState);
}

/**
 * Trips the breaker and pushes one alert.
 *
 * A trip on a breaker that still holds keeps the original: the first non-200 is
 * the one that explains what happened, and re-alerting would train the
 * maintainer to ignore the channel. One that has stopped holding is replaced -
 * that is the retry two days on being refused, and what came back this time is
 * the news.
 *
 * The flag is written again at once if R2 fails it (see
 * [TRIP_WRITE_ATTEMPTS]). If it still cannot be written, this pushes that
 * instead and throws, saying whether the next run will ask again.
 */
export async function trip(
  store: ObjectStore,
  alerting: Alerting,
  source: string,
  failure: { status: number; url: string },
  now: Date,
  /**
   * The trip a retry went out under, when there is one. The stored flag
   * already carries this attempt's `attempted_at` by then and would read as a
   * trip still holding, when what came back is a fresh refusal.
   */
  retried: BreakerState | null = null,
): Promise<BreakerState> {
  const existing = retried ?? (await readBreaker(store, source));
  if (existing !== null && holds(existing, now)) {
    return existing;
  }

  const state: BreakerState = {
    source,
    status: failure.status,
    url: failure.url,
    note: explain(failure.status),
    tripped_at: now.toISOString(),
  };
  try {
    await writeTripFlag(store, state);
  } catch (error) {
    // The breaker failing at its one job, so the run fails and the maintainer
    // is told, in words that say what it costs. A fresh trip that was not
    // stored is no trip, and the next run asks again. A refused retry's
    // attempt was written before the request left, so the flag already stored
    // holds for two more days and only what came back this time is lost.
    const consequence =
      retried === null
        ? `and the next run will ask ${new URL(failure.url).host} again`
        : `but the trip of ${retried.tripped_at} stands, with this attempt, until ` +
          clearsAt({ ...retried, attempted_at: now.toISOString() }).toISOString();
    // The reason last, where explainFailure expects a wrapped one to be.
    const message =
      `${source} breaker could not be recorded, ${consequence}: HTTP ${failure.status} ` +
      `from ${failure.url} (${state.note}), and R2 failed the write: ${explainFailure(error)}`;
    await notifyMaintainer(alerting, {
      title: `Gloaming: ${source} breaker could not be recorded`,
      body: message,
    });
    throw new Error(message, { cause: error });
  }
  await store.put(knownKey(source), JSON.stringify(state), { contentType: "application/json" });

  await notifyMaintainer(alerting, {
    title: `Gloaming: ${source} breaker tripped${existing === null ? "" : " again"}`,
    body: `HTTP ${state.status} from ${state.url} - ${state.note}.\n\n${waitsUntil(state)}`,
  });

  return state;
}

/**
 * Announces a reset by hand, the first time a run finds one, and forgets the
 * trip so the next run does not announce it again.
 */
async function noticeResetByHand(
  store: ObjectStore,
  alerting: Alerting,
  source: string,
): Promise<void> {
  const stored = await store.get(knownKey(source));
  if (stored === null) {
    return;
  }
  const known = JSON.parse(stored) as BreakerState;
  await store.delete(knownKey(source));
  await notifyMaintainer(alerting, {
    title: `Gloaming: ${source} breaker cleared by hand`,
    body:
      `It had tripped at ${known.tripped_at} on HTTP ${known.status} from ${known.url}. ` +
      `Querying as normal again.`,
  });
}

/**
 * Refuses to start a request to [url] once the run's upstream time is spent.
 *
 * Failed as a request that never connected is, because none was made: no
 * response arrived, so a closed breaker stays closed. See `budget.ts`.
 */
function requireUpstreamTime(query: BreakerQuery): void {
  const left = upstreamMillisLeft();
  if (left <= 0) {
    throw new Error(`did not ask ${query.url}: no time left in the run`);
  }
  if (left < (query.needsMillis ?? 0)) {
    throw new Error(
      `did not ask ${query.url}: too little time left in the run to finish it ` +
        `(${Math.round(left / 1000)} s of the ${Math.round((query.needsMillis ?? 0) / 1000)} s it is given)`,
    );
  }
}

export interface BreakerQuery {
  url: string;
  userAgent: string;
  /**
   * The least of the run's upstream time that must be left for this request
   * to be started at all. For a large download, which is worse cut off part
   * way than not begun. Left out, any time at all is enough.
   */
  needsMillis?: number;
}

/**
 * Fetches through the breaker: refuses to query while a trip holds, and trips
 * it on any non-200. Once a trip has held for two days the request goes out,
 * announced first; a 200 clears the flag, and no answer at all holds it for
 * another two days.
 *
 * Redirects are deliberately not followed. A followed 301 would arrive as a 200
 * from wherever it pointed, and 301 is the one code that means "this URL is
 * legacy and will stop working".
 *
 * A connection that fails outright, or a request cut off by its time limit,
 * leaves a closed breaker alone: no response arrived, so it is not the signal
 * the policy is about, and a transient network fault must not demand a human
 * before elements can refresh again. It still fails the run, which is what the health record and its alert exist for -
 * carrying the URL and the reason, because `fetch failed` on its own does not
 * say even which host was being asked. On an attempt two days on it is a
 * failed attempt like any other, and waits another two days.
 */
export async function fetchThroughBreaker(
  store: ObjectStore,
  alerting: Alerting,
  source: string,
  query: BreakerQuery,
  now: Date,
): Promise<Response> {
  const tripped = await readBreaker(store, source);
  // The attempt is written down before it goes out, not after it comes back.
  // A run can be killed while the request is in flight - the systemd unit
  // stops it at 180 seconds - and an attempt that left no record would let
  // the next run, two hours later, send another.
  let waiting: BreakerState | null = null;
  if (tripped !== null && holds(tripped, now)) {
    throw new BreakerTrippedError(tripped);
  }
  // Before the attempt is written, so a run out of time does not spend the
  // two-day retry without sending it.
  requireUpstreamTime(query);
  if (tripped === null) {
    await noticeResetByHand(store, alerting, source);
  } else {
    waiting = { ...tripped, attempted_at: now.toISOString() };
    await record(store, waiting);
    await notifyMaintainer(alerting, {
      title: `Gloaming: ${source} breaker trying again`,
      body:
        `Tripped at ${tripped.tripped_at} on HTTP ${tripped.status} from ${tripped.url}, ` +
        `and not cleared by hand. One request is going to ${query.url} now.`,
    });
  }

  let response: Response;
  try {
    // Again, because writing the attempt and announcing it take time too. A
    // retry that runs out here has been written down and is not sent, and is
    // reported as getting no answer: it waits two days like one.
    requireUpstreamTime(query);
    response = await fetchOrExplain(alerting.fetch, query.url, {
      headers: { "User-Agent": query.userAgent },
      redirect: "manual",
      // Running out of time is no answer, exactly as a connection that never
      // opened: a closed breaker stays closed and a retry waits two days.
      signal: upstreamSignal(),
    });
  } catch (error) {
    if (waiting !== null) {
      await notifyMaintainer(alerting, {
        title: `Gloaming: ${source} breaker got no answer`,
        body: `${explainFailure(error)}.\n\nThe trip stands. ${waitsUntil(waiting)}`,
      });
    }
    throw error;
  }

  if (!response.ok) {
    throw new BreakerTrippedError(
      await trip(
        store,
        alerting,
        source,
        { status: response.status, url: query.url },
        now,
        tripped,
      ),
    );
  }
  if (tripped !== null) {
    await store.delete(breakerKey(source));
    await store.delete(knownKey(source));
    await notifyMaintainer(alerting, {
      title: `Gloaming: ${source} breaker cleared itself`,
      body: `HTTP ${response.status} from ${query.url}. Querying as normal again.`,
    });
  }
  return response;
}
